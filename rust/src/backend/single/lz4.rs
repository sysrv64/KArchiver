//! Ordinary LZ4 frame input. The codec itself still validates data and checksums.

use std::io::{self, BufRead, BufReader, Read};
use std::ops::Range;

use lz4_flex::frame::FrameDecoder;

use crate::io_util::{cancel_error, is_cancelled};

const FRAME_MAGIC: [u8; 4] = [0x04, 0x22, 0x4d, 0x18];
const LEGACY_MAGIC: [u8; 4] = [0x02, 0x21, 0x4c, 0x18];

enum Part {
    Block,
    Payload(usize),
    Trailer(usize),
    End,
}

/// Give the decoder exactly one modern frame and retain its framing state.
/// FrameDecoder's zero-sized read is ambiguous: it can mean an empty block,
/// the end of a frame, or a missing next block header. Do not treat it as EOF
/// until the complete EndMark and optional content checksum have been read.
struct FrameInput<R: Read> {
    source: BufReader<R>,
    header: [u8; 19],
    pending: Range<usize>,
    flags: u8,
    part: Part,
}

impl<R: Read> FrameInput<R> {
    fn new(mut source: BufReader<R>) -> io::Result<Self> {
        let mut header = [0; 19];
        source.read_exact(&mut header[..7])?;
        if header[..4] != FRAME_MAGIC {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "expected an LZ4 data frame",
            ));
        }
        let flags = header[4];
        let size = 7 + usize::from(flags & 0x08 != 0) * 8 + usize::from(flags & 0x01 != 0) * 4;
        source.read_exact(&mut header[7..size])?;
        Ok(Self {
            source,
            header,
            pending: 0..size,
            flags,
            part: Part::Block,
        })
    }

    fn finished(&self) -> bool {
        self.pending.is_empty() && matches!(self.part, Part::End)
    }
}

impl<R: Read> Read for FrameInput<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.pending.is_empty() && matches!(self.part, Part::Block) {
            // lz4_flex maps UnexpectedEof at a block word to success. Distinguish
            // this from clean EOF between fully completed frames.
            self.source
                .read_exact(&mut self.header[..4])
                .map_err(|err| {
                    if err.kind() == io::ErrorKind::UnexpectedEof {
                        io::Error::new(
                            io::ErrorKind::InvalidData,
                            "missing LZ4 block or end marker",
                        )
                    } else {
                        err
                    }
                })?;
            let word = u32::from_le_bytes(self.header[..4].try_into().unwrap());
            self.pending = 0..4;
            self.part = if word == 0 {
                if self.flags & 0x04 != 0 {
                    Part::Trailer(4)
                } else {
                    Part::End
                }
            } else {
                let size = (word & 0x7fff_ffff) as usize + usize::from(self.flags & 0x10 != 0) * 4;
                if size == 0 {
                    Part::Block
                } else {
                    Part::Payload(size)
                }
            };
        }
        if !self.pending.is_empty() {
            let count = buf.len().min(self.pending.len());
            let end = self.pending.start + count;
            buf[..count].copy_from_slice(&self.header[self.pending.start..end]);
            self.pending.start = end;
            return Ok(count);
        }
        let (remaining, after) = match &mut self.part {
            Part::Payload(left) => (left, Part::Block),
            Part::Trailer(left) => (left, Part::End),
            Part::End => return Ok(0),
            Part::Block => unreachable!("block header staged above"),
        };
        let cap = buf.len().min(*remaining);
        let count = self.source.read(&mut buf[..cap])?;
        if count == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "incomplete LZ4 frame",
            ));
        }
        *remaining -= count;
        if *remaining == 0 {
            self.part = after;
        }
        Ok(count)
    }
}

struct Frames<R: Read>(Option<FrameDecoder<FrameInput<R>>>);

impl<R: Read> Read for Frames<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        while let Some(decoder) = self.0.as_mut() {
            let n = decoder.read(buf)?;
            if n != 0 {
                return Ok(n);
            }
            // Empty blocks/frames may produce no output for the outer cancel guard.
            if is_cancelled() {
                return Err(cancel_error());
            }
            if decoder.get_ref().finished() {
                let mut source = self.0.take().unwrap().into_inner().source;
                if at_eof(&mut source)? {
                    return Ok(0);
                }
                // A fresh decoder releases the previous block buffers and allows
                // the next frame to use a different block size or link mode.
                self.0 = Some(FrameDecoder::new(FrameInput::new(source)?));
            }
        }
        Ok(0)
    }
}

fn at_eof<R: Read>(source: &mut BufReader<R>) -> io::Result<bool> {
    loop {
        match source.fill_buf() {
            Ok(bytes) => return Ok(bytes.is_empty()),
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(err),
        }
    }
}

pub(crate) fn open<R: Read + 'static>(mut source: BufReader<R>) -> io::Result<Box<dyn Read>> {
    at_eof(&mut source)?;
    if source.buffer().starts_with(&LEGACY_MAGIC) {
        // The old format intentionally has no EndMark. Preserve that reader.
        Ok(Box::new(FrameDecoder::new(source)))
    } else {
        Ok(Box::new(Frames(Some(FrameDecoder::new(FrameInput::new(
            source,
        )?)))))
    }
}
