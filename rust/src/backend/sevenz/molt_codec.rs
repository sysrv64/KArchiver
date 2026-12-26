// 7z folder coder graphs need a dedicated bounded decoder: unlike a ZIP
// member, LZMA1 properties are in the 7z index and a folder can include a
// chain of length-preserving filters. Keep ownership of each decoder so
// its exact input consumption can be checked at EOF.
use std::{cell::Cell, io::Read, rc::Rc};

type MoltBuf<R> = std::io::BufReader<R>;

// 7z's PPMd7 stream has a known unpacked size and need not write an end
// marker. Do not let the dependency convert a premature packed EOF into a
// successful terminal read. The surrounding folder checks the exact
// plaintext length, every substream CRC, and complete packed consumption.
pub(crate) struct Ppmd7Input<R>(R);
impl<R: std::io::Read> std::io::Read for Ppmd7Input<R> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        use std::io::ErrorKind;
        let count = self.0.read(out).map_err(|err| {
            if err.kind() == ErrorKind::UnexpectedEof {
                ErrorKind::InvalidData.into()
            } else {
                err
            }
        })?;
        if count == 0 && !out.is_empty() {
            return Err(ErrorKind::InvalidData.into());
        }
        Ok(count)
    }
}

// Swap2/Swap4 reverse complete fixed-width words in the decoded stream.
// A short final word stays byte-for-byte unchanged. Read-ahead is bounded
// and independent of caller chunk boundaries (including a one-byte sink).
pub(crate) struct SwapReader<R> {
    inner: R,
    width: usize,
    buffer: Box<[u8; 65536]>,
    position: usize,
    end: usize,
    eof: bool,
}

impl<R: std::io::Read> SwapReader<R> {
    fn new(inner: R, width: usize) -> Self {
        Self {
            inner,
            width,
            buffer: Box::new([0; 65536]),
            position: 0,
            end: 0,
            eof: false,
        }
    }
}

impl<R: std::io::Read> std::io::Read for SwapReader<R> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        if self.position == self.end {
            if self.eof {
                return Ok(0);
            }
            self.position = 0;
            self.end = 0;
            // Full buffer length is divisible by either word width. An
            // incomplete word can only appear after genuine decoder EOF.
            while self.end < self.buffer.len() {
                match self.inner.read(&mut self.buffer[self.end..]) {
                    Ok(0) => {
                        self.eof = true;
                        break;
                    }
                    Ok(n) => self.end += n,
                    Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(e),
                }
            }
            for word in self.buffer[..self.end].chunks_exact_mut(self.width) {
                word.reverse();
            }
        }
        let count = out.len().min(self.end - self.position);
        out[..count].copy_from_slice(&self.buffer[self.position..self.position + count]);
        self.position += count;
        Ok(count)
    }
}

// RFC 7932 raw streams and the published 7-Zip ZS/zstdmt framing:
// https://github.com/mcmilk/zstdmt
// Each framed block starts with 16 bytes (magic, metadata size, exact packed
// size, BR signature, 64 KiB output-size hint). Decode each block separately;
// never allocate from the untrusted hint, nor skip an unknown header/suffix.
const BROTLI_FRAME_MAGIC: [u8; 4] = [0x50, 0x2a, 0x4d, 0x18];
// Hard cap live allocation across all three decoder allocator types. RFC
// 7932 limits the history to 16 MiB; 40 MiB also permits its growth overlap
// and bounded Huffman/model tables. The decoder reports empty cells as
// allocation failure, including genuine system allocation exhaustion.
const BROTLI_WORKSPACE: usize = 40 * 1024 * 1024;
#[derive(Default)]
struct BrotliBudget {
    used: Cell<usize>,
    failed: Cell<bool>,
}

#[derive(Clone)]
struct BrotliAllocator(Rc<BrotliBudget>);

struct BrotliAllocation<T> {
    data: Vec<T>,
    budget: Option<Rc<BrotliBudget>>,
    bytes: usize,
}
impl<T> Default for BrotliAllocation<T> {
    fn default() -> Self {
        Self {
            data: Vec::new(),
            budget: None,
            bytes: 0,
        }
    }
}
impl<T> Drop for BrotliAllocation<T> {
    fn drop(&mut self) {
        if let Some(budget) = &self.budget {
            budget.used.set(budget.used.get() - self.bytes);
        }
    }
}
impl<T> brotli_decompressor::SliceWrapper<T> for BrotliAllocation<T> {
    fn slice(&self) -> &[T] {
        &self.data
    }
}
impl<T> brotli_decompressor::SliceWrapperMut<T> for BrotliAllocation<T> {
    fn slice_mut(&mut self) -> &mut [T] {
        &mut self.data
    }
}
impl<T: Default + Clone> brotli_decompressor::Allocator<T> for BrotliAllocator {
    type AllocatedMemory = BrotliAllocation<T>;
    fn alloc_cell(&mut self, len: usize) -> Self::AllocatedMemory {
        let allocate = || {
            let bytes = len.checked_mul(std::mem::size_of::<T>())?;
            if self.0.used.get().checked_add(bytes)? > BROTLI_WORKSPACE {
                return None;
            }
            let mut data = Vec::new();
            data.try_reserve_exact(len).ok()?;
            // Account allocated capacity, not just logical length.
            let bytes = data.capacity().checked_mul(std::mem::size_of::<T>())?;
            let used = self.0.used.get().checked_add(bytes)?;
            if used > BROTLI_WORKSPACE {
                return None;
            }
            data.resize(len, T::default());
            self.0.used.set(used);
            Some(BrotliAllocation {
                data,
                budget: Some(self.0.clone()),
                bytes,
            })
        };
        allocate().unwrap_or_else(|| {
            self.0.failed.set(true);
            BrotliAllocation::default()
        })
    }
    fn free_cell(&mut self, data: Self::AllocatedMemory) {
        drop(data);
    }
}

type BrotliState =
    brotli_decompressor::BrotliState<BrotliAllocator, BrotliAllocator, BrotliAllocator>;
fn strict_brotli_state(budget: &Rc<BrotliBudget>) -> BrotliState {
    let alloc = BrotliAllocator(budget.clone());
    // Strict mode disallows the large-window extension and custom dictionary.
    BrotliState::new_strict(alloc.clone(), alloc.clone(), alloc)
}

struct BrotliFrame {
    packed: u64,
    limit: u64,
    written: u64,
}

pub(crate) struct BrotliReader<R> {
    input: MoltBuf<R>,
    state: BrotliState,
    budget: Rc<BrotliBudget>,
    remaining: u64,
    prefix: [u8; 4],
    prefix_at: usize,
    prefix_end: usize,
    framed: bool,
    frame: Option<BrotliFrame>,
    initialized: bool,
    finished: bool,
    failed: bool,
}

impl<R: std::io::Read> BrotliReader<R> {
    fn new(input: MoltBuf<R>, size: u64) -> Self {
        let budget = Rc::new(BrotliBudget::default());
        Self {
            input,
            state: strict_brotli_state(&budget),
            budget,
            remaining: size,
            prefix: [0; 4],
            prefix_at: 0,
            prefix_end: 0,
            framed: false,
            frame: None,
            initialized: false,
            finished: false,
            failed: false,
        }
    }

    fn read_frame_metadata(&mut self) -> std::io::Result<()> {
        use std::io::ErrorKind;
        let mut metadata = [0; 12];
        self.input.read_exact(&mut metadata)?;
        let packed = u64::from(u32::from_le_bytes(metadata[4..8].try_into().unwrap()));
        let hint = u64::from(u16::from_le_bytes(metadata[10..].try_into().unwrap()));
        if metadata[..4] != [8, 0, 0, 0] || metadata[8..10] != *b"BR" || packed == 0 || hint == 0 {
            return Err(ErrorKind::InvalidData.into());
        }
        self.frame = Some(BrotliFrame {
            packed,
            limit: hint * 65536,
            written: 0,
        });
        // The new state starts without a heap workspace. Dropping the old
        // state releases its allocations before decoding the next frame.
        self.state = strict_brotli_state(&self.budget);
        Ok(())
    }

    fn initialize(&mut self) -> std::io::Result<()> {
        // Preserve raw prefix bytes even from a reader returning short reads.
        while self.prefix_end < self.prefix.len() {
            match self.input.read(&mut self.prefix[self.prefix_end..]) {
                Ok(0) => break,
                Ok(n) => self.prefix_end += n,
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
        self.framed = self.prefix_end == 4 && self.prefix == BROTLI_FRAME_MAGIC;
        if self.framed {
            self.prefix_at = self.prefix_end;
            self.read_frame_metadata()?;
        }
        self.initialized = true;
        Ok(())
    }

    fn read_chunk(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        use brotli_decompressor::{BrotliDecompressStream, BrotliResult};
        use std::io::{BufRead, ErrorKind};
        if self.finished {
            return Ok(0);
        }
        if !self.initialized {
            self.initialize()?;
        }
        loop {
            if self.framed && self.frame.is_none() {
                if self.remaining == 0 {
                    if !self.input.fill_buf()?.is_empty() {
                        return Err(ErrorKind::InvalidData.into());
                    }
                    self.finished = true;
                    return Ok(0);
                }
                let mut magic = [0; 4];
                self.input.read_exact(&mut magic)?;
                if magic != BROTLI_FRAME_MAGIC {
                    return Err(ErrorKind::InvalidData.into());
                }
                self.read_frame_metadata()?;
            }
            // At declared EOF, a one-byte probe detects excess plaintext.
            let logical_limit = self.frame.as_ref().map_or(self.remaining, |frame| {
                self.remaining.min(frame.limit - frame.written)
            });
            let cap = out
                .len()
                .min(65536)
                .min(usize::try_from(logical_limit.saturating_add(1)).unwrap_or(usize::MAX));
            let prefix = self.prefix_at < self.prefix_end;
            let input = if prefix {
                &self.prefix[self.prefix_at..self.prefix_end]
            } else {
                self.input.fill_buf()?
            };
            let len = input
                .len()
                .min(65536)
                .min(self.frame.as_ref().map_or(usize::MAX, |f| {
                    usize::try_from(f.packed).unwrap_or(usize::MAX)
                }));
            let (mut available_in, mut input_offset) = (len, 0);
            let (mut available_out, mut output_offset, mut total_out) = (cap, 0, 0);
            let result = BrotliDecompressStream(
                &mut available_in,
                &mut input_offset,
                &input[..len],
                &mut available_out,
                &mut output_offset,
                &mut out[..cap],
                &mut total_out,
                &mut self.state,
            );
            if self.budget.failed.get()
                || input_offset.checked_add(available_in) != Some(len)
                || output_offset.checked_add(available_out) != Some(cap)
                || output_offset as u64 > logical_limit
            {
                return Err(ErrorKind::InvalidData.into());
            }
            if prefix {
                self.prefix_at += input_offset;
            } else {
                self.input.consume(input_offset);
            }
            self.remaining -= output_offset as u64;
            if let Some(frame) = self.frame.as_mut() {
                frame.packed -= input_offset as u64;
                frame.written += output_offset as u64;
            }
            match result {
                BrotliResult::ResultSuccess => {
                    if let Some(frame) = self.frame.take() {
                        // Exact packed frame consumption; no zero-output
                        // insertions or unowned bytes in a declared extent.
                        if frame.packed != 0 || frame.written == 0 {
                            return Err(ErrorKind::InvalidData.into());
                        }
                    } else {
                        if self.remaining != 0
                            || self.prefix_at != self.prefix_end
                            || !self.input.fill_buf()?.is_empty()
                        {
                            return Err(ErrorKind::InvalidData.into());
                        }
                        self.finished = true;
                        return Ok(output_offset);
                    }
                    if output_offset != 0 {
                        return Ok(output_offset);
                    }
                }
                BrotliResult::ResultFailure => return Err(ErrorKind::InvalidData.into()),
                BrotliResult::NeedsMoreInput if len == 0 || available_in != 0 => {
                    return Err(ErrorKind::UnexpectedEof.into());
                }
                BrotliResult::NeedsMoreInput | BrotliResult::NeedsMoreOutput => {
                    if output_offset != 0 {
                        return Ok(output_offset);
                    }
                    if input_offset == 0 {
                        return Err(ErrorKind::InvalidData.into());
                    }
                }
            }
        }
    }
}

impl<R: std::io::Read> std::io::Read for BrotliReader<R> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        if self.failed {
            return Err(std::io::ErrorKind::InvalidData.into());
        }
        let result = self.read_chunk(out);
        self.failed = result.is_err();
        result
    }
}

pub(crate) enum MoltSevenZDecoder<R: std::io::Read> {
    Copy(Box<MoltBuf<R>>),
    Deflate(Box<flate2::bufread::DeflateDecoder<MoltBuf<R>>>),
    Deflate64(Box<crate::strict_deflate64::StrictDeflate64<MoltBuf<R>>>),
    Bzip2(Box<bzip2::bufread::BzDecoder<MoltBuf<R>>>),
    Brotli(Box<BrotliReader<R>>),
    Zstd(Box<zstd::stream::read::Decoder<'static, MoltBuf<R>>>),
    Lzma1(Box<lzma_rust2::LzmaReader<MoltBuf<R>>>),
    Lzma2(Box<lzma_rust2::Lzma2Reader<MoltBuf<R>>>),
    Ppmd7(Box<ppmd_rust::Ppmd7Decoder<Ppmd7Input<MoltBuf<R>>>>, u64),
    Bcj(Box<lzma_rust2::filter::bcj::BcjReader<Box<Self>>>),
    Delta(Box<lzma_rust2::filter::delta::DeltaReader<Box<Self>>>),
    Swap(Box<SwapReader<Box<Self>>>),
}

impl<R: std::io::Read> std::io::Read for MoltSevenZDecoder<R> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Self::Copy(reader) => reader.read(out),
            Self::Deflate(reader) => reader.read(out),
            Self::Deflate64(reader) => reader.read(out),
            Self::Bzip2(reader) => reader.read(out),
            Self::Brotli(reader) => reader.read(out),
            Self::Zstd(reader) => reader.read(out),
            Self::Lzma1(reader) => reader.read(out),
            Self::Lzma2(reader) => reader.read(out),
            Self::Ppmd7(reader, remaining) => {
                let n = out
                    .len()
                    .min(usize::try_from(*remaining).unwrap_or(usize::MAX));
                if n == 0 {
                    return Ok(0);
                }
                let count = reader.read(&mut out[..n])?;
                if count == 0 {
                    return Err(std::io::ErrorKind::InvalidData.into());
                }
                *remaining -= count as u64;
                Ok(count)
            }
            Self::Bcj(reader) => reader.read(out),
            Self::Delta(reader) => reader.read(out),
            Self::Swap(reader) => reader.read(out),
        }
    }
}

impl<R: std::io::Read> MoltSevenZDecoder<R> {
    pub(crate) fn new(
        reader: MoltBuf<R>,
        codec: i32,
        properties: &[u8],
        size: u64,
    ) -> Option<Self> {
        if !matches!(codec, -20 | -22 | -23) && !properties.is_empty() {
            return None;
        }
        Some(match codec {
            -4 => Self::Copy(Box::new(reader)),
            -1 => Self::Deflate(Box::new(flate2::bufread::DeflateDecoder::new(reader))),
            -15 => Self::Deflate64(Box::new(crate::strict_deflate64::StrictDeflate64::new(
                reader,
            ))),
            -2 => Self::Bzip2(Box::new(bzip2::bufread::BzDecoder::new(reader))),
            -23 => {
                super::molt_brotli_properties(properties)?;
                Self::Brotli(Box::new(BrotliReader::new(reader, size)))
            }
            -3 => {
                let mut decoder = zstd::stream::read::Decoder::with_buffer(reader)
                    .ok()?
                    .single_frame();
                decoder.window_log_max(25).ok()?;
                Self::Zstd(Box::new(decoder))
            }
            -20 => {
                let (props, dictionary) = super::molt_lzma1_properties(properties)?;
                let mut decoder =
                    lzma_rust2::LzmaReader::new_with_props(reader, size, props, dictionary, None)
                        .ok()?;
                decoder.set_relaxed_end_condition(false);
                Self::Lzma1(Box::new(decoder))
            }
            -22 => {
                let (order, model) = super::molt_ppmd7_properties(properties)?;
                let decoder =
                    ppmd_rust::Ppmd7Decoder::new(Ppmd7Input(reader), order, model).ok()?;
                Self::Ppmd7(Box::new(decoder), size)
            }
            4096..=33_554_432 => Self::Lzma2(Box::new(lzma_rust2::Lzma2Reader::new(
                reader,
                codec as u32,
                None,
            ))),
            _ => return None,
        })
    }

    pub(crate) fn input(&mut self) -> &mut MoltBuf<R> {
        match self {
            Self::Copy(reader) => reader,
            Self::Deflate(reader) => reader.get_mut(),
            Self::Deflate64(reader) => reader.inner_mut(),
            Self::Bzip2(reader) => reader.get_mut(),
            Self::Brotli(reader) => &mut reader.input,
            Self::Zstd(reader) => reader.get_mut(),
            Self::Lzma1(reader) => reader.inner_mut(),
            Self::Lzma2(reader) => reader.inner_mut(),
            Self::Ppmd7(reader, _) => &mut reader.get_mut().0,
            Self::Bcj(reader) => reader.inner_mut().input(),
            Self::Delta(reader) => reader.inner_mut().input(),
            Self::Swap(reader) => reader.inner.input(),
        }
    }

    pub(crate) fn verify_finished(self) -> Option<()> {
        match self {
            // LZMA1 has an additional private read-ahead buffer. Outer EOF
            // alone does not prove that the packed extent was consumed.
            Self::Lzma1(reader) => {
                let (reader, unused) = reader.into_parts();
                (unused.is_empty() && reader.buffer().is_empty()).then_some(())
            }
            Self::Ppmd7(reader, remaining) => {
                (remaining == 0 && reader.get_ref().0.buffer().is_empty()).then_some(())
            }
            Self::Brotli(reader) => (reader.finished
                && !reader.failed
                && reader.remaining == 0
                && reader.input.buffer().is_empty())
            .then_some(()),
            Self::Deflate64(mut reader) => reader.inner_mut().buffer().is_empty().then_some(()),
            Self::Bcj(reader) => reader.into_inner().verify_finished(),
            Self::Delta(reader) => reader.into_inner().verify_finished(),
            Self::Swap(reader) => {
                if !reader.eof || reader.position != reader.end {
                    return None;
                }
                reader.inner.verify_finished()
            }
            _ => Some(()), // pump_decoder_checked checked the outer buffer.
        }
    }

    pub(crate) fn filter(self, spec: i64) -> Option<Self> {
        use lzma_rust2::filter::{bcj::BcjReader, delta::DeltaReader};
        let (tag, offset) = super::molt_filter_descriptor(spec)?;
        let reader = Box::new(self);
        let bcj = match tag {
            1..=256 => {
                return Some(Self::Delta(Box::new(DeltaReader::new(
                    reader,
                    tag as usize,
                ))));
            }
            -1 => BcjReader::new_x86(reader, offset),
            -2 => BcjReader::new_arm(reader, offset),
            -3 => BcjReader::new_arm_thumb(reader, offset),
            -4 => BcjReader::new_arm64(reader, offset),
            -5 => BcjReader::new_ppc(reader, offset),
            -6 => BcjReader::new_sparc(reader, offset),
            -7 => BcjReader::new_ia64(reader, offset),
            -8 => BcjReader::new_riscv(reader, offset),
            -9 | -10 => {
                return Some(Self::Swap(Box::new(SwapReader::new(
                    reader,
                    if tag == -9 { 2 } else { 4 },
                ))));
            }
            _ => return None,
        };
        Some(Self::Bcj(Box::new(bcj)))
    }
}

#[cfg(test)]
mod brotli_tests {
    use super::*;
    use brotli_decompressor::{Allocator, SliceWrapper};

    #[test]
    fn molt_brotli_allocator_shares_live_budget_and_reclaims() {
        let budget = Rc::new(BrotliBudget::default());
        budget.used.set(BROTLI_WORKSPACE - 8);
        let mut first = BrotliAllocator(budget.clone());
        let mut second = first.clone();
        let cell: BrotliAllocation<u32> = first.alloc_cell(2);
        assert_eq!(cell.slice().len(), 2);
        assert_eq!(budget.used.get(), BROTLI_WORKSPACE);
        let refused: BrotliAllocation<u8> = second.alloc_cell(1);
        assert!(refused.slice().is_empty());
        assert!(budget.failed.get());
        drop(cell);
        assert_eq!(budget.used.get(), BROTLI_WORKSPACE - 8);
    }
}
