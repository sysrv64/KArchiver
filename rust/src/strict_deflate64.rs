//! ZIP method 9 (Enhanced Deflate), from the PKWARE APPNOTE and RFC 1951.
//! Only reads bytes needed by the current symbol; callers can check for a
//! packed suffix without mistaking Huffman lookahead for consumption.
use std::io::{self, Read};
use std::sync::OnceLock;

const WINDOW: usize = 1 << 16;
const MAX_BITS: usize = 15;

pub(crate) struct StrictDeflate64<R> {
    input: BitInput<R>,
    block: Block,
    last: bool,
    window: Box<[u8; WINDOW]>,
    next: usize,
    history: usize,
    match_left: usize,
    match_distance: usize,
    dynamic: Option<Box<Trees>>,
}

enum Block {
    Header,
    Stored(usize),
    Fixed,
    Dynamic,
    End,
}

impl<R: Read> StrictDeflate64<R> {
    pub(crate) fn new(reader: R) -> Self {
        Self {
            input: BitInput {
                reader,
                bits: 0,
                available: 0,
            },
            block: Block::Header,
            last: false,
            window: Box::new([0; WINDOW]),
            next: 0,
            history: 0,
            match_left: 0,
            match_distance: 0,
            dynamic: None,
        }
    }

    pub(crate) fn inner_mut(&mut self) -> &mut R {
        &mut self.input.reader
    }

    fn remember(&mut self, byte: u8) {
        self.window[self.next] = byte;
        self.next = (self.next + 1) & (WINDOW - 1);
        self.history = (self.history + 1).min(WINDOW);
    }

    fn finish_block(&mut self) {
        self.dynamic = None;
        self.block = if self.last { Block::End } else { Block::Header };
    }

    fn read_header(&mut self) -> io::Result<()> {
        self.last = self.input.take(1)? != 0;
        self.block = match self.input.take(2)? {
            0 => {
                self.input.align();
                let len = self.input.take(16)?;
                let complement = self.input.take(16)?;
                if len != !complement {
                    return Err(invalid("Deflate64 stored block length mismatch"));
                }
                Block::Stored(usize::from(len))
            }
            1 => Block::Fixed,
            2 => {
                self.dynamic = Some(Box::new(Trees::read(&mut self.input)?));
                Block::Dynamic
            }
            _ => return Err(invalid("Reserved Deflate64 block type")),
        };
        Ok(())
    }
}

impl<R: Read> Read for StrictDeflate64<R> {
    fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
        let mut written = 0;
        while written < output.len() {
            if self.match_left != 0 {
                let length = self.match_left.min(output.len() - written);
                for byte in &mut output[written..written + length] {
                    *byte = self.window[self.next.wrapping_sub(self.match_distance) & (WINDOW - 1)];
                    self.remember(*byte);
                }
                self.match_left -= length;
                written += length;
                continue;
            }
            match self.block {
                Block::End => break,
                Block::Header => self.read_header()?,
                Block::Stored(remaining) => {
                    let length = remaining.min(output.len() - written);
                    let decoded = &mut output[written..written + length];
                    self.input.reader.read_exact(decoded)?;
                    for &byte in decoded.iter() {
                        self.remember(byte);
                    }
                    written += length;
                    if length == remaining {
                        self.finish_block();
                    } else {
                        self.block = Block::Stored(remaining - length);
                    }
                }
                Block::Fixed | Block::Dynamic => {
                    let trees = match &self.dynamic {
                        Some(trees) => trees.as_ref(),
                        None => Trees::fixed(),
                    };
                    match trees.literals.symbol(&mut self.input)? {
                        literal @ 0..=255 => {
                            output[written] = literal as u8;
                            self.remember(literal as u8);
                            written += 1;
                        }
                        256 => self.finish_block(),
                        code @ 257..=285 => {
                            let (base, width) = length_code(code);
                            let length = base + usize::from(self.input.take(width)?);
                            let distance = trees.distances.symbol(&mut self.input)?;
                            let (base, width) = distance_code(distance)?;
                            let distance = base + usize::from(self.input.take(width)?);
                            if distance > self.history {
                                return Err(invalid(
                                    "Deflate64 distance exceeds available history",
                                ));
                            }
                            self.match_left = length;
                            self.match_distance = distance;
                        }
                        _ => return Err(invalid("Reserved Deflate64 length code")),
                    }
                }
            }
        }
        Ok(written)
    }
}

// RFC 1951 codes 257–284 keep their regular lengths. Method 9 repurposes
// code 285: its sixteen extra bits give lengths from 3 through 65538.
fn length_code(code: u16) -> (usize, u8) {
    match code {
        257..=264 => (usize::from(code - 254), 0),
        265..=284 => {
            let i = code - 265;
            let width = (i / 4 + 1) as u8;
            ((usize::from(i % 4 + 4) << width) + 3, width)
        }
        285 => (3, 16),
        _ => unreachable!("length code is validated by the caller"),
    }
}

fn distance_code(code: u16) -> io::Result<(usize, u8)> {
    match code {
        0..=3 => Ok((usize::from(code + 1), 0)),
        4..=31 => {
            let width = (code / 2 - 1) as u8;
            Ok(((usize::from(code % 2 + 2) << width) + 1, width))
        }
        _ => Err(invalid("Invalid Deflate64 distance code")),
    }
}

struct BitInput<R> {
    reader: R,
    bits: u32,
    available: u8,
}

impl<R: Read> BitInput<R> {
    fn take(&mut self, width: u8) -> io::Result<u16> {
        while self.available < width {
            let mut byte = [0];
            self.reader.read_exact(&mut byte)?;
            self.bits |= u32::from(byte[0]) << self.available;
            self.available += 8;
        }
        let value = self.bits & ((1 << width) - 1);
        self.bits >>= width;
        self.available -= width;
        Ok(value as u16)
    }

    fn align(&mut self) {
        self.bits = 0;
        self.available = 0;
    }
}

struct Trees {
    literals: Huffman,
    distances: Huffman,
}

impl Trees {
    fn fixed() -> &'static Self {
        static FIXED: OnceLock<Trees> = OnceLock::new();
        FIXED.get_or_init(|| {
            let mut literals = [8; 288];
            literals[144..256].fill(9);
            literals[256..280].fill(7);
            Self {
                literals: Huffman::new(&literals, false, false).expect("fixed literal tree"),
                distances: Huffman::new(&[5; 32], false, false).expect("fixed distance tree"),
            }
        })
    }

    fn read<R: Read>(input: &mut BitInput<R>) -> io::Result<Self> {
        let nl = usize::from(input.take(5)?) + 257;
        let nd = usize::from(input.take(5)?) + 1;
        let nc = usize::from(input.take(4)?) + 4;
        if nl > 286 {
            return Err(invalid("Too many Deflate64 literal codes"));
        }
        // RFC 1951 §3.2.7: order of the code-length alphabet on disk.
        const ORDER: [usize; 19] = [
            16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
        ];
        let mut meta = [0; 19];
        for &index in &ORDER[..nc] {
            meta[index] = input.take(3)? as u8;
        }
        let alphabet = Huffman::new(&meta, false, false)?;
        let mut lengths = [0; 286 + 32];
        let mut index = 0;
        while index < nl + nd {
            let (length, count) = match alphabet.symbol(input)? {
                value @ 0..=15 => (value as u8, 1),
                16 if index > 0 => (lengths[index - 1], usize::from(input.take(2)?) + 3),
                17 => (0, usize::from(input.take(3)?) + 3),
                18 => (0, usize::from(input.take(7)?) + 11),
                _ => return Err(invalid("Invalid Deflate64 code-length repeat")),
            };
            if count > nl + nd - index {
                return Err(invalid("Deflate64 code-length repeat exceeds alphabet"));
            }
            lengths[index..index + count].fill(length);
            index += count;
        }
        if lengths[256] == 0 {
            return Err(invalid("Deflate64 literal tree has no end marker"));
        }
        Ok(Self {
            literals: Huffman::new(&lengths[..nl], true, false)?,
            distances: Huffman::new(&lengths[nl..nl + nd], true, true)?,
        })
    }
}

struct Huffman {
    count: [u16; MAX_BITS + 1],
    symbols: [u16; 288],
    max: usize,
}

impl Huffman {
    fn new(lengths: &[u8], allow_single: bool, allow_empty: bool) -> io::Result<Self> {
        let mut tree = Self {
            count: [0; MAX_BITS + 1],
            symbols: [0; 288],
            max: 0,
        };
        for &length in lengths {
            if length != 0 {
                let length = usize::from(length);
                tree.count[length] += 1;
                tree.max = tree.max.max(length);
            }
        }
        if tree.max == 0 && allow_empty && lengths.len() == 1 {
            return Ok(tree);
        }

        let mut unused = 1i32;
        let mut offsets = [0usize; MAX_BITS + 1];
        let mut next = 0;
        for (bits, &count) in tree.count.iter().enumerate().skip(1) {
            unused = unused * 2 - i32::from(count);
            if unused < 0 {
                return Err(invalid("Oversubscribed Deflate64 Huffman tree"));
            }
            offsets[bits] = next;
            next += usize::from(count);
        }
        if unused != 0 && !(allow_single && tree.max == 1) {
            return Err(invalid("Incomplete Deflate64 Huffman tree"));
        }
        for (symbol, &length) in lengths.iter().enumerate() {
            if length != 0 {
                let index = &mut offsets[usize::from(length)];
                tree.symbols[*index] = symbol as u16;
                *index += 1;
            }
        }
        Ok(tree)
    }

    fn symbol<R: Read>(&self, input: &mut BitInput<R>) -> io::Result<u16> {
        // Canonical values are ordered first by width, then by symbol.
        // On the wire a Huffman code is read most significant bit first,
        // unlike extra-bit integers. Stop at the first complete code.
        let (mut code, mut first, mut index) = (0u32, 0u32, 0usize);
        for bits in 1..=self.max {
            code = (code << 1) | u32::from(input.take(1)?);
            let count = u32::from(self.count[bits]);
            if (first..first + count).contains(&code) {
                return Ok(self.symbols[index + (code - first) as usize]);
            }
            first = (first + count) << 1;
            index += count as usize;
        }
        Err(invalid("Unknown Deflate64 Huffman code"))
    }
}

fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufReader, Cursor};

    // Fixed Huffman block: "hello" literals followed by a 315-byte method-9 match.
    const SHORT: &[u8] = &[0xcb, 0x48, 0xcd, 0xc9, 0xc9, 0x1f, 0xc5, 0x09, 0x20, 0x00];
    // A zlib Z_HUFFMAN_ONLY dynamic block. No method-specific lengths or distances.
    const DYNAMIC: &str = "05c1b10900000083b06b850e82ff6f4d8636b4a10d6d68431bdad08636b4a10d6d68431bdad08636b4a10d6d68431bdad08636b4a10d6d68431bdad08636b4a10d6d68431bdad08636b4a10d6d68431bdad08636b4a10d6d68431bdad08636b4a10d6d68431bdad00e";

    fn hex(s: &str) -> Vec<u8> {
        s.as_bytes()
            .as_chunks::<2>()
            .0
            .iter()
            .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
            .collect()
    }

    fn exact(packed: &[u8], capacity: usize, out_chunk: usize) -> io::Result<Vec<u8>> {
        let mut reader =
            StrictDeflate64::new(BufReader::with_capacity(capacity, Cursor::new(packed)));
        let mut output = Vec::new();
        let mut chunk = vec![0; out_chunk];
        loop {
            let n = reader.read(&mut chunk)?;
            if n == 0 {
                break;
            }
            output.extend_from_slice(&chunk[..n]);
        }
        // Same two checks as the production bridge: no bytes prefetched but
        // unused, and no unread bytes from the declared packed extent.
        let inner = reader.inner_mut();
        if inner.get_ref().position() != packed.len() as u64 || !inner.buffer().is_empty() {
            return Err(invalid("trailing input"));
        }
        Ok(output)
    }

    fn wide_fixture() -> (Vec<u8>, Vec<u8>) {
        let seed: Vec<_> = (0..1024).map(|i| ((i * 73) ^ (i >> 3)) as u8).collect();
        // Non-final stored prefix, then two fixed codes. The final match uses
        // distance 65536 and length 65538, both impossible in deflate.
        let mut packed = vec![0, 0, 4, 0xff, 0xfb];
        packed.extend_from_slice(&seed);
        packed.extend_from_slice(&hex("1beddfcfffa3ffffffff0700"));
        let expected = seed.iter().copied().cycle().take(131_074).collect();
        (packed, expected)
    }

    #[test]
    fn exact_across_input_and_output_boundaries() {
        let plain = b"hello".repeat(64);
        let dynamic = hex(DYNAMIC);
        let (wide, expected) = wide_fixture();
        for (packed, raw) in [
            (SHORT, plain.as_slice()),
            (dynamic.as_slice(), plain.as_slice()),
            (wide.as_slice(), expected.as_slice()),
            (&[3, 0], &[]),
        ] {
            for capacity in [1, 7, 32, 4096] {
                for out_chunk in [1, 31, 65_536] {
                    assert_eq!(exact(packed, capacity, out_chunk).unwrap(), raw);
                }
            }
        }
    }

    #[test]
    fn rejects_missing_final_marker_corrupt_header_and_packed_suffix() {
        let (wide, _) = wide_fixture();
        for packed in [SHORT, &hex(DYNAMIC), &wide] {
            for n in 0..packed.len() {
                assert!(
                    exact(&packed[..n], 23, 4096).is_err(),
                    "accepted prefix {n}"
                );
            }
            for n in 1..=16 {
                let extra = [packed, &vec![0; n]].concat();
                assert!(exact(&extra, 65536, 4096).is_err());
                assert!(exact(&extra, 1, 4096).is_err());
            }
        }
        assert!(exact(&[7], 8, 8).is_err()); // Reserved block type.
        assert!(exact(&[1, 0, 0, 0, 0], 8, 8).is_err()); // Invalid stored length complement.
        let mut no_final = SHORT.to_vec();
        no_final[0] &= !1;
        assert!(exact(&no_final, 8, 8).is_err()); // Correct payload, no final block.
    }

    #[test]
    fn rejects_lengths_with_no_history_and_invalid_alphabets() {
        // Fixed codes: length 3, distance 1, end-of-block, with no initial byte.
        assert!(exact(&[0x03, 0x02, 0x00], 16, 32).is_err());
        assert!(Huffman::new(&[1, 1, 1], false, false).is_err());
        assert!(Huffman::new(&[2], true, false).is_err());
        assert!(Huffman::new(&[1], true, false).is_ok());
        let no_distances = Huffman::new(&[0], true, true).unwrap();
        assert!(
            no_distances
                .symbol(&mut BitInput {
                    reader: &[0][..],
                    bits: 0,
                    available: 0
                })
                .is_err()
        );
    }
}
