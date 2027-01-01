//! One metered descriptor set per isolated request. Decoder cursors share the byte
//! budget but not an offset, including when they revisit metadata after a seek.

use crate::error::{ArchiveError, Result};
use crate::io_util;
use std::fs::{File, Metadata};
use std::io::{self, Read, Seek, SeekFrom};
use std::sync::{Arc, Mutex};

struct Ledger {
    remaining: u64,
    refused: Option<Refusal>,
}

#[derive(Clone, Copy)]
enum Refusal {
    Limit,
    Truncated,
    Io(io::ErrorKind),
}

impl Refusal {
    fn io_error(self) -> io::Error {
        match self {
            Self::Limit => io_util::limit_error(),
            Self::Truncated => {
                io::Error::new(io::ErrorKind::UnexpectedEof, "inspection input truncated")
            }
            Self::Io(kind) => io::Error::new(kind, "inspection input read failed"),
        }
    }
}

struct Part {
    file: File,
    metadata: Metadata,
    start: u64,
}

struct Source {
    parts: Vec<Part>,
    ledger: Mutex<Ledger>,
}

#[derive(Clone)]
pub(crate) struct InspectionReader {
    source: Arc<Source>,
    position: u64,
    start: u64,
    length: u64,
    zip_directory: Option<Arc<[u8]>>,
}

impl InspectionReader {
    #[cfg(test)]
    pub(super) fn new(file: File, metadata: Metadata, budget: u64) -> Self {
        Self::from_parts(vec![(file, metadata)], budget).unwrap()
    }

    pub(super) fn from_parts(files: Vec<(File, Metadata)>, budget: u64) -> Result<Self> {
        let mut length = 0u64;
        let mut parts = Vec::with_capacity(files.len());
        let multi = files.len() > 1;
        if files.is_empty() || files.len() > super::MAX_PARTS {
            return Err(ArchiveError::limit("invalid volume count"));
        }
        #[cfg(unix)]
        let mut identities = std::collections::HashSet::new();
        for (file, metadata) in files {
            #[cfg(unix)]
            {
                use std::os::unix::fs::MetadataExt;
                if !identities.insert((metadata.dev(), metadata.ino())) {
                    return Err(ArchiveError::invalid("duplicate volume"));
                }
            }
            if multi && metadata.len() == 0 {
                return Err(ArchiveError::invalid("empty volume"));
            }
            let start = length;
            length = length
                .checked_add(metadata.len())
                .filter(|n| *n <= i64::MAX as u64)
                .ok_or_else(|| ArchiveError::limit("volume extent overflow"))?;
            parts.push(Part {
                file,
                metadata,
                start,
            });
        }
        Ok(Self {
            source: Arc::new(Source {
                parts,
                ledger: Mutex::new(Ledger {
                    remaining: budget,
                    refused: None,
                }),
            }),
            position: 0,
            zip_directory: None,
            start: 0,
            length,
        })
    }

    // Hide the four-byte split marker. Cloned cursors share the normalized
    // directory, the same read budget and the same pinned payload descriptors.
    pub(super) fn with_zip_directory(mut self, physical: u64, bytes: Vec<u8>) -> Self {
        self.start = 4;
        self.position = 0;
        self.length = physical - self.start + bytes.len() as u64;
        self.zip_directory = Some(bytes.into());
        self
    }

    pub(crate) fn metadata(&self) -> &Metadata {
        &self.source.parts[0].metadata
    }

    pub(crate) fn len(&self) -> u64 {
        self.length
    }

    pub(crate) fn volumes(&self) -> impl ExactSizeIterator<Item = Self> + '_ {
        self.source.parts.iter().map(|part| Self {
            source: Arc::clone(&self.source),
            position: 0,
            zip_directory: None,
            start: part.start,
            length: part.metadata.len(),
        })
    }

    /// A decoder may translate an IO error to a skipped entry, a password
    /// diagnostic or a partial result. Never publish such a result as success
    /// if the shared source refused the read.
    pub(crate) fn run<T>(self, work: impl FnOnce(Self) -> Result<T>) -> Result<T> {
        let source = Arc::clone(&self.source);
        let result = work(self);
        io_util::check_cancelled()?;
        let ledger = source
            .ledger
            .lock()
            .map_err(|_| io::Error::other("inspection accounting unavailable"))?;
        match ledger.refused {
            Some(Refusal::Limit) => Err(ArchiveError::limit("inspection physical input budget")),
            Some(Refusal::Truncated) => Err(ArchiveError::invalid("inspection input truncated")),
            Some(fault) => Err(ArchiveError::Io(fault.io_error())),
            None => result,
        }
    }
}

#[cfg(unix)]
fn read_at(file: &File, out: &mut [u8], position: u64) -> io::Result<usize> {
    std::os::unix::fs::FileExt::read_at(file, out, position)
}

#[cfg(not(unix))]
fn read_at(_: &File, _: &mut [u8], _: u64) -> io::Result<usize> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "isolated descriptor inspection requires Unix",
    ))
}

impl Read for InspectionReader {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if io_util::is_cancelled() {
            return Err(io_util::cancel_error());
        }
        if out.is_empty() || self.position >= self.length {
            return Ok(0);
        }
        let mut ledger = self
            .source
            .ledger
            .lock()
            .map_err(|_| io::Error::other("inspection accounting unavailable"))?;
        if let Some(refusal) = ledger.refused {
            return Err(refusal.io_error());
        }
        if ledger.remaining == 0 {
            ledger.refused = Some(Refusal::Limit);
            return Err(io_util::limit_error());
        }
        let payload_end = self.length - self.zip_directory.as_ref().map_or(0, |b| b.len() as u64);
        if let Some(tail) = &self.zip_directory
            && self.position >= payload_end
        {
            let offset = (self.position - payload_end) as usize;
            let count = (out.len() as u64)
                .min(ledger.remaining)
                .min(self.length - self.position) as usize;
            out[..count].copy_from_slice(&tail[offset..offset + count]);
            ledger.remaining -= count as u64;
            self.position += count as u64;
            return Ok(count);
        }
        let absolute = self.start + self.position;
        let index = self.source.parts.partition_point(|p| p.start <= absolute) - 1;
        let part = &self.source.parts[index];
        let offset = absolute - part.start;
        let want = (out.len() as u64)
            .min(ledger.remaining)
            .min(part.metadata.len() - offset)
            .min(payload_end - self.position) as usize;
        let count = read_at(&part.file, &mut out[..want], offset).inspect_err(|error| {
            // Interrupted reads are retryable and spent no bytes.
            if error.kind() != io::ErrorKind::Interrupted {
                ledger.refused = Some(Refusal::Io(error.kind()));
            }
        })?;
        if count == 0 {
            ledger.refused = Some(Refusal::Truncated);
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "inspection input truncated",
            ));
        }
        ledger.remaining -= count as u64;
        self.position += count as u64;
        Ok(count)
    }
}

impl Seek for InspectionReader {
    fn seek(&mut self, position: SeekFrom) -> io::Result<u64> {
        if io_util::is_cancelled() {
            return Err(io_util::cancel_error());
        }
        self.position = match position {
            SeekFrom::Start(value) => Some(value),
            SeekFrom::Current(delta) => self.position.checked_add_signed(delta),
            SeekFrom::End(delta) => self.length.checked_add_signed(delta),
        }
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid inspection seek"))?;
        Ok(self.position)
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::io::Write;

    fn fixture(budget: u64) -> (File, InspectionReader) {
        let mut owner = tempfile::tempfile().unwrap();
        owner.write_all(b"abcdefgh").unwrap();
        let source = InspectionReader::new(
            owner.try_clone().unwrap(),
            owner.metadata().unwrap(),
            budget,
        );
        (owner, source)
    }

    #[test]
    fn independent_probe_reseeks_charge_one_budget_even_if_a_decoder_ignores_the_limit() {
        let (mut owner, reader) = fixture(5);
        owner.seek(SeekFrom::Start(7)).unwrap();
        let error = reader
            .run(|mut main| {
                let mut probe = main.clone();
                let mut sample = [0; 3];
                main.read_exact(&mut sample)?;
                assert_eq!(&sample, b"abc");
                probe.read_exact(&mut sample[..2])?;
                assert_eq!(&sample[..2], b"ab");
                assert_eq!(main.stream_position()?, 3);
                assert_eq!(probe.stream_position()?, 2);
                assert!(probe.read(&mut sample).is_err());
                Ok(())
            })
            .unwrap_err();
        assert!(matches!(error, ArchiveError::LimitExceeded(_)));
        assert_eq!(owner.stream_position().unwrap(), 7);
    }

    #[test]
    fn zip_catalog_charges_both_preflight_and_decoder_against_the_same_source() {
        let mut writer = zip::ZipWriter::new(tempfile::tempfile().unwrap());
        writer
            .start_file("note.txt", zip::write::SimpleFileOptions::default())
            .unwrap();
        writer.write_all(b"ordinary catalog fixture").unwrap();
        let file = writer.finish().unwrap();
        let metadata = file.metadata().unwrap();
        // This small archive fits entirely in the ZIP tail scan. A second
        // central-directory pass cannot reuse those same bytes for free.
        let list = |budget| {
            let reader = InspectionReader::new(file.try_clone().unwrap(), metadata.clone(), budget);
            reader.run(|file| {
                crate::backend::zip::inspect_from_file(
                    file,
                    None,
                    &mut super::super::CatalogBudget::new(4096)?,
                )
            })
        };
        assert_eq!(list(64 * 1024).unwrap().entries[0].name, "note.txt");
        assert!(matches!(
            list(metadata.len()),
            Err(ArchiveError::LimitExceeded(_))
        ));
    }

    #[test]
    fn exact_budget_at_eof_and_empty_reads_are_not_failures() {
        let (_, reader) = fixture(8);
        reader
            .run(|mut source| {
                let mut all = Vec::new();
                source.read_to_end(&mut all)?;
                assert_eq!(all, b"abcdefgh");
                assert_eq!(source.read(&mut [0])?, 0);
                source.rewind()?;
                assert_eq!(source.read(&mut [])?, 0);
                assert!(source.seek(SeekFrom::End(-9)).is_err());
                assert_eq!(source.stream_position()?, 0);
                Ok(())
            })
            .unwrap();
    }

    #[test]
    fn reads_ignore_appended_bytes_and_report_concurrent_truncation() {
        let (mut owner, reader) = fixture(64);
        owner.write_all(b"extra").unwrap();
        reader
            .clone()
            .run(|mut source| {
                assert_eq!(source.seek(SeekFrom::End(0))?, 8);
                assert_eq!(source.metadata().len(), 8);
                assert_eq!(source.read(&mut [0])?, 0);
                Ok(())
            })
            .unwrap();
        owner.set_len(3).unwrap();
        let error = reader
            .run(|mut source| {
                source.seek(SeekFrom::Start(3))?;
                assert_eq!(
                    source.read(&mut [0]).unwrap_err().kind(),
                    io::ErrorKind::UnexpectedEof
                );
                Ok(())
            })
            .unwrap_err();
        assert!(matches!(error, ArchiveError::Invalid(_)));
    }
}
