# Sift

Enable **Sift** in Search settings. Sift searches archives under the current browser folder without changing the archive. An archive hit is a single row for the original archive. Its details identify a matching member; for text hits they include the format, member path, line number when available, and an excerpt. Standard file actions still act on the archive, not on that member. Plain text files can also appear with `content:`.

Sift skips KArchiver’s trash even when hidden files are shown. The browser’s hidden-file setting applies to both loose files and dot-prefixed files or folders inside archives. Ordinary folders named `Trash` are still searchable.

| Query | What it searches |
| --- | --- |
| `archive:manual` | An entry name containing “manual”. |
| `content:"disk usage"` | Eligible text files, including archive entries when Sift is enabled. |
| `entry:*.txt content:"disk usage"` | Text only in entries whose basename matches the glob. |
| `ext:zip entryext:md entrymax:1MiB content:install` | Markdown entries up to 1 MiB in outer ZIP files. |
| `entry:config case:sensitive mode:names` | Entry names containing “config”, preserving case and without reading contents. |

- `name:`, `ext:`, `size:` and `date:` describe the **outer file**. Use `entry:`, `entryext:`, `entrymin:`, `entrymax:`, `entryafter:` or `entrybefore:` to constrain **members**. An entry path filter without wildcards is a substring; a glob uses `*` and `?`. Include a slash to apply a glob to the member path rather than the basename.
- `entryregex:` is a bounded matcher for member paths, not a Java regular expression. Globs and regular expressions allow at most 62 pattern atoms. Supported regex syntax: literals, dot, character classes and ranges, `*`, `+`, `?`, anchors and escaped punctuation. It does not support groups, alternation or backreferences.
- With `mode:names`, plain terms match member paths; combining it with `content:` yields no match. With `mode:both`, each plain term can match the member path or its text. Explicit `name:` still describes the outer filename and `content:` still requires a text match. `case:sensitive` and `case:insensitive` set case matching for the query. Entry date bounds are inclusive UTC calendar days (`YYYY-MM-DD`); ZIP DOS timestamps have no timezone and keep their recorded calendar date. An unknown timestamp does not satisfy a date filter. The existing outer `date:` filter still uses local time.
- Repeated `archive:` or `content:` terms can match different eligible members of an archive, just as in existing saved queries. A result displays one representative hit, not an exhaustive list.
- The per-file content scan limit in Search settings bounds eligible content. Skipped entries are not negative matches: an archive can contain other readable results. The status shows counts for encrypted data and scan limits when reported; an encrypted header can prevent enumeration entirely.

### Format limits

Sift reads one archive layer. On Android 10+ the [isolated worker](ISOLATED_ZIP_INSPECTION.md) accepts regular single-file inputs and supported raw ZIP/7z splits and RAR volumes. Each pass allows 256 MiB of source reads, 64 MiB of decoded content and 16,384 entries. These limits apply to background search only.

- **ZIP**: scans cleartext stored, Deflate and Bzip2 entries. Names can be indexed without decoding the payload.
- **TAR and compressed TAR**: uncompressed TAR can skip a payload by seeking. Compressed TAR may need to decode earlier bytes to reach the next header, so skipped payloads also consume the archive's decoding budget.
- **7Z and RAR**: eligible members are searchable. Solid blocks may require decoding preceding entries. Oversized dictionaries/blocks, unsupported coder chains, and protected content are not decoded.
- **Standalone gzip, bzip2, xz, Zstandard and LZ4**: treated as one member named after the file without its final compression suffix. Unknown member sizes do not satisfy size filters.

For supported solid 7z folders, [Spanvisor 0.2.0-beta.1](https://crates.io/crates/spanvisor) retains only selected member ranges during the existing full-folder decode. All decoded bytes still count toward Sift’s limits, and available folder and member CRCs are checked before matches are accepted. Selected payload is limited to 32 MiB per folder and 64 MiB across concurrent captures; quota refusals count as skipped limits. This does not reduce the required solid decode or change the other formats.

Isolated queries bypass the shared metadata cache. The ordinary scanner caches metadata only. A direct file's path, modification time or size change invalidates its metadata index. SAF/elevated descriptors do not share this cache.
