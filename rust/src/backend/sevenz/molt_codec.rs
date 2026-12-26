// 7z folder coder graphs need a dedicated bounded decoder: unlike a ZIP
// member, LZMA1 properties are in the 7z index and a folder can include a
// chain of length-preserving filters. Keep ownership of each decoder so
// its exact input consumption can be checked at EOF.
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

pub(crate) enum MoltSevenZDecoder<R: std::io::Read> {
    Copy(Box<MoltBuf<R>>),
    Deflate(Box<flate2::bufread::DeflateDecoder<MoltBuf<R>>>),
    Deflate64(Box<crate::strict_deflate64::StrictDeflate64<MoltBuf<R>>>),
    Bzip2(Box<bzip2::bufread::BzDecoder<MoltBuf<R>>>),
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
        if !matches!(codec, -20 | -22) && !properties.is_empty() {
            return None;
        }
        Some(match codec {
            -4 => Self::Copy(Box::new(reader)),
            -1 => Self::Deflate(Box::new(flate2::bufread::DeflateDecoder::new(reader))),
            -15 => Self::Deflate64(Box::new(crate::strict_deflate64::StrictDeflate64::new(
                reader,
            ))),
            -2 => Self::Bzip2(Box::new(bzip2::bufread::BzDecoder::new(reader))),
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
