# KArchiver feature codenames

Use the same short name in the interface, issue titles, logs written by testers and design discussions. Keep the English spelling in every locale. Pair each name with a localized description on its settings screen.

| Name | Feature | Where to find it | Code reference |
| --- | --- | --- | --- |
| **Molt** | Low-space extraction | Archive settings and the Extract dialog | `lowSpaceZipEnabled`, `LowSpaceZipEngine` |
| **Sift** | [Archive member and content search](docs/SIFT.md) | Search settings | `searchInArchives` |
| **Glimpse** | [APK icons and SVG previews](docs/GLIMPSE.md) | File settings; also applies to Favorites | `apkSvgPreviews`, `FileLeadingContent` |

## Scope

**Molt** reclaims space by permanently shrinking the source archive after verified batches. Keep a backup. The name covers the extraction mode, including pause and recovery. Bridge is the existing read-only space planner. Its estimates never authorize changes to a file.

**Sift** searches entry names and eligible contents inside supported archives. Include the archive format and the content-search setting in bug reports.

**Glimpse** controls package icons and SVG thumbnails. Photo and video thumbnails are independent. When reporting a missing preview, include the file type and the screen where it occurred.

## Maintenance

Keep preference keys, file formats and public APIs stable when a label changes. Reserve new names for features that benefit from a shared shorthand. Update this table and all localized labels in the same commit. Keep destructive-action warnings explicit even when the mode name is visible.
