//! Match all remaining literal terms while walking each line only once. Unicode folding is
//! shared between terms. Memory is independent of line length; physical line numbers are
//! retained across fragments.
use std::borrow::Cow;

const WINDOW: usize = 32 * 1024;
pub(super) struct Matcher<'a> {
    terms: &'a [String],
    sensitive: bool,
    found: Vec<bool>,
    hits: Vec<(usize, u64, String)>,
    line: u64,
    partial: String,
    overlap: usize,
}

impl<'a> Matcher<'a> {
    pub(super) fn new(terms: &'a [String], sensitive: bool, found: &[bool]) -> Self {
        // Unicode lowercase can contract a scalar's UTF-8 byte count. Each output scalar
        // comes from at most four input bytes; keep enough original bytes to bridge a cut.
        let overlap = terms.iter().map(String::len).max().unwrap_or(0) * 4 + 4;
        Self {
            terms,
            sensitive,
            found: found.to_vec(),
            hits: Vec::new(),
            line: 1,
            partial: String::new(),
            overlap,
        }
    }
    fn inspect(&mut self) {
        if self.partial.is_empty() || self.found.iter().all(|v| *v) {
            return;
        }
        let hay: Cow<'_, str> = if self.sensitive
            || self
                .partial
                .bytes()
                .all(|b| b.is_ascii() && !b.is_ascii_uppercase())
        {
            (&self.partial[..]).into()
        } else {
            self.partial.to_lowercase().into()
        };
        for (i, n) in self.terms.iter().enumerate() {
            if self.found[i] {
                continue;
            }
            if let Some(folded_pos) = hay.find(n) {
                let pos = if self.sensitive
                    || self.partial.is_ascii()
                    || matches!(hay, Cow::Borrowed(_))
                {
                    folded_pos
                } else {
                    let mut left = folded_pos;
                    self.partial
                        .char_indices()
                        .find_map(|(i, c)| {
                            let folded_width = c.to_lowercase().map(char::len_utf8).sum::<usize>();
                            if left < folded_width {
                                Some(i)
                            } else {
                                left -= folded_width;
                                None
                            }
                        })
                        .unwrap_or(self.partial.len())
                };
                let snippet = crate::content_search::snippet(self.partial.as_bytes(), pos);
                self.hits.push((i, self.line, snippet));
                self.found[i] = true;
            }
        }
    }
    pub(super) fn feed(&mut self, text: &str) {
        if self.found.iter().all(|v| *v) {
            return;
        }
        for piece in text.split_inclusive('\n') {
            let ended = piece.ends_with('\n');
            self.partial.push_str(if ended {
                &piece[..piece.len() - 1]
            } else {
                piece
            });
            if ended {
                self.inspect();
                self.partial.clear();
                self.line += 1;
            } else if self.partial.len() > WINDOW {
                self.inspect();
                let at = self
                    .partial
                    .floor_char_boundary(self.partial.len().saturating_sub(self.overlap));
                self.partial.drain(..at);
            }
        }
    }
    pub(super) fn finish(mut self) -> Vec<(usize, u64, String)> {
        self.inspect();
        self.hits
    }
}
