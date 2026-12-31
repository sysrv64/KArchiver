//! Retain only selected members of a decoded solid 7z folder. The existing
//! decoder still produces the full folder; existing size and CRC checks remain
//! authoritative. No capture survives the current search operation.
use crate::{ArchiveError, Result};
use spanvisor::{CaptureBudget, Delivery, Goal, Limits, Need, Plan, Tap, Ticket, Verdict};
use std::io::Read;
use std::ops::Range;
use std::sync::LazyLock;
use std::sync::atomic::{AtomicBool, Ordering};

use super::{MAX_ENTRIES, MIB};

pub(super) const FOLDER_LIMIT: u64 = 32 * MIB;
// Bound selected payload across concurrent Sift searches, independently of
// each search's existing decoded-byte and decoder-memory limits.
static SOLID_CAPTURE_BUDGET: LazyLock<CaptureBudget> =
    LazyLock::new(|| CaptureBudget::new(2 * FOLDER_LIMIT as usize));
const IO_CHUNK: usize = 16 * 1024;
// A pass-local revision: one already-open decoder, no persistent cache or reuse.
const REVISION: u64 = 0;

pub(super) struct FolderCapture {
    tap: Tap,
    ticket: Ticket,
    decoded_size: u64,
    expected_crc: Option<u32>,
}

impl FolderCapture {
    pub(super) fn new(
        decoded_size: u64,
        spans: &[Range<u64>],
        expected_crc: Option<u32>,
    ) -> Result<Self> {
        Self::with_budget(decoded_size, spans, expected_crc, &SOLID_CAPTURE_BUDGET)
    }

    fn with_budget(
        decoded_size: u64,
        spans: &[Range<u64>],
        expected_crc: Option<u32>,
        budget: &CaptureBudget,
    ) -> Result<Self> {
        let goal = if expected_crc.is_some() {
            Goal::Check
        } else {
            // No folder checksum => no checked-verdict claim. The host still
            // requires exact length and verifies each selected member's CRC.
            Goal::Prefix(decoded_size)
        };
        let need = if expected_crc.is_some() {
            Need::Checked
        } else {
            Need::Preview
        };
        let mut plan = Plan::new(
            REVISION,
            decoded_size,
            goal,
            Limits {
                decoded: FOLDER_LIMIT,
                retained: FOLDER_LIMIT as usize,
                disclosed: FOLDER_LIMIT as usize,
                windows: MAX_ENTRIES,
                members: MAX_ENTRIES,
            },
        )
        .map_err(ArchiveError::limit)?;
        let mut windows = Vec::new();
        windows
            .try_reserve_exact(spans.len())
            .map_err(ArchiveError::limit)?;
        for (ordinal, span) in spans.iter().enumerate() {
            plan.member(ordinal as u64, span.clone())
                .map_err(ArchiveError::invalid)?;
            let length = span.end - span.start;
            let permit = plan
                .grant(ordinal as u64, 0..length, need)
                .map_err(ArchiveError::invalid)?;
            windows.push(permit.window(0..length).map_err(ArchiveError::invalid)?);
        }
        // One atomic ticket avoids repeatedly merging the range union.
        let ticket = plan.request(&windows).map_err(ArchiveError::limit)?;
        let tap = plan
            .begin_with_budget(budget)
            .map_err(ArchiveError::limit)?;
        Ok(Self {
            tap,
            ticket,
            decoded_size,
            expected_crc,
        })
    }

    /// Consume exactly the same fixed-size read_exact chunks as the original
    /// full-folder reader. In particular, do not add an EOF probe, read ahead,
    /// or seek back to satisfy optional windows.
    pub(super) fn decode(
        mut self,
        decoder: &mut dyn Read,
        cancelled: &AtomicBool,
    ) -> Result<(Delivery, Ticket)> {
        let mut block = [0u8; IO_CHUNK];
        let mut offset = 0;
        let mut crc = self.expected_crc.map(|_| crc32fast::Hasher::new());
        while offset < self.decoded_size {
            if cancelled.load(Ordering::Relaxed) {
                return Err(ArchiveError::Cancelled);
            }
            let count = (self.decoded_size - offset).min(IO_CHUNK as u64) as usize;
            let chunk = &mut block[..count];
            decoder.read_exact(chunk)?;
            if let Some(hasher) = &mut crc {
                hasher.update(chunk);
            }
            self.tap
                .push(REVISION, offset, chunk)
                .map_err(ArchiveError::invalid)?;
            offset += count as u64;
        }
        if cancelled.load(Ordering::Relaxed) {
            return Err(ArchiveError::Cancelled);
        }
        let verdict = match (self.expected_crc, crc) {
            (Some(expected), Some(hasher)) => {
                if hasher.finalize() != expected {
                    return Err(ArchiveError::invalid("7z CRC mismatch"));
                }
                Verdict::Passed
            }
            (Some(_), None) => return Err(ArchiveError::invalid("missing 7z CRC calculation")),
            (None, _) => Verdict::Unchecked,
        };
        let delivery = self
            .tap
            .finish(REVISION, verdict)
            .map_err(ArchiveError::invalid)?;
        Ok((delivery, self.ticket))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{self, Cursor};
    use zesven::checksum::{Checksum, Crc32};

    struct TraceReader {
        input: Cursor<Vec<u8>>,
        requests: Vec<usize>,
    }

    impl Read for TraceReader {
        fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
            self.requests.push(output.len());
            self.input.read(output)
        }
    }

    #[test]
    fn selected_windows_share_a_full_crc_pass_without_extra_reads() {
        let mut data = vec![b'x'; 100_000];
        data[10..15].copy_from_slice(b"first");
        data[99_990..99_996].copy_from_slice(b"second");
        let budget = CaptureBudget::new(11);
        let capture = FolderCapture::with_budget(
            data.len() as u64,
            &[10..15, 99_990..99_996],
            Some(Crc32::compute(&data)),
            &budget,
        )
        .unwrap();
        let mut reader = TraceReader {
            input: Cursor::new(data.clone()),
            requests: Vec::new(),
        };
        let (delivery, ticket) = capture
            .decode(&mut reader, &AtomicBool::new(false))
            .unwrap();
        let mut baseline = TraceReader {
            input: Cursor::new(data.clone()),
            requests: Vec::new(),
        };
        let mut full = vec![0u8; data.len()];
        for block in full.chunks_mut(IO_CHUNK) {
            baseline.read_exact(block).unwrap();
        }
        assert_eq!(reader.requests, baseline.requests);
        assert_eq!(reader.input.position(), data.len() as u64);
        assert_eq!(delivery.verdict(), Verdict::Passed);
        assert_eq!(delivery.cost().decoded, data.len() as u64);
        assert_eq!(delivery.cost().retained, 11);
        assert_eq!(
            delivery.open(ticket).unwrap(),
            [b"first".as_slice(), b"second".as_slice()]
        );
        assert_eq!(budget.reserved(), 11);
        drop(delivery);
        assert_eq!(budget.reserved(), 0);
    }

    #[test]
    fn corrupted_or_short_folder_never_releases_views() {
        let budget = CaptureBudget::new(2);
        for (data, expected_crc) in [(b"ab".as_slice(), Some(0)), (b"a".as_slice(), None)] {
            let capture =
                FolderCapture::with_budget(2, std::slice::from_ref(&(0..2)), expected_crc, &budget)
                    .unwrap();
            assert!(
                capture
                    .decode(&mut Cursor::new(data), &AtomicBool::new(false))
                    .is_err()
            );
            assert_eq!(budget.reserved(), 0);
        }
    }

    #[test]
    fn corruption_in_an_unselected_predecessor_invalidates_the_whole_capture() {
        let budget = CaptureBudget::new(2);
        let capture = FolderCapture::with_budget(
            4,
            std::slice::from_ref(&(2..4)),
            Some(Crc32::compute(b"abok")),
            &budget,
        )
        .unwrap();
        assert!(
            capture
                .decode(&mut Cursor::new(b"xyok"), &AtomicBool::new(false))
                .is_err()
        );
        assert_eq!(budget.reserved(), 0);
    }

    #[test]
    fn no_crc_never_claims_verified_and_cancellation_releases_quota() {
        let budget = CaptureBudget::new(2);
        let capture =
            FolderCapture::with_budget(4, std::slice::from_ref(&(1..3)), None, &budget).unwrap();
        let (delivery, ticket) = capture
            .decode(&mut Cursor::new(b"abcd"), &AtomicBool::new(false))
            .unwrap();
        assert_eq!(delivery.verdict(), Verdict::Unchecked);
        assert_eq!(delivery.open(ticket).unwrap(), [b"bc".as_slice()]);
        drop(delivery);
        let capture =
            FolderCapture::with_budget(4, std::slice::from_ref(&(1..3)), None, &budget).unwrap();
        assert!(
            FolderCapture::with_budget(4, std::slice::from_ref(&(1..3)), None, &budget).is_err()
        );
        let mut reader = Cursor::new(b"abcd");
        assert!(matches!(
            capture.decode(&mut reader, &AtomicBool::new(true)),
            Err(ArchiveError::Cancelled)
        ));
        assert_eq!(reader.position(), 0);
        assert_eq!(budget.reserved(), 0);
    }
}
