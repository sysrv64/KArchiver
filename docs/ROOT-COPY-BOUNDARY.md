# Root copy boundary

`RootEngine.copyInto` no longer uses a privileged, path-based recursive
copy/chown/chmod/rename sequence on shared directories.

- If the application's UID can read the source and write the destination,
  the existing transactional ordinary-file copy is used. A readable symbolic
  link can be copied as a link through that ordinary route.
- If only the source requires root, files are read through the existing
  bounded, descriptor-checked staging path, into app-private cache. A
  directory is staged through bounded nonrecursive directory measurements
  and per-file checks. Links, unknown metadata, incomplete listings and
  changed directory listings cause refusal, not a partial publish. This does
  not promise an atomic filesystem snapshot while another writer changes
  source bytes. App-owned cache destinations can publish the complete stage
  without a second byte copy. Other app-writable destinations are published
  by the existing app-UID transaction.
- Root-only destination publication has no generic untrusted-directory
  fallback. It first verifies the private stage's device, inode and app UID
  in the root namespace, and requires a real root-owned ancestor chain with
  no group or other write permission. It can create a missing directory
  only below a verified parent. It creates an exclusive, root-owned
  temporary directory in that chain and moves the complete payload to the
  exact destination name. Unknown metadata, symbolic paths, an unsupported
  exact-target move, special-file destinations, or inability to move a
  complete payload all fail closed. Existing nonempty directory replacement
  is not supported in this root-only route. Root-published output uses a
  restrictive umask; it does not recursively grant ownership or access.
- Root copy, extraction push and compression no longer run an unconditional
  elevated mkdir before this admission. Compression output requests
  no-replace publication; if listing its destination parent is unavailable,
  it refuses before publication.

**Compatibility:** another application's `Android/data` directory normally
does not meet the root-only trusted-parent policy. When the normal app UID
cannot write it, an existing SAF/authorized broker route is needed; root
copy/extract/compress into such a directory can no longer silently fall back
to the unsafe shell operation. A source whose canonical path disagrees with
the descriptor in the root namespace is also refused. Ordinary local copies
and authorized root reads to app-writable storage do not require a new
privileged transport.

The ownership proof constrains a different unprivileged process, not a
hostile root actor, changes to mount namespaces, or an already compromised
app UID. Separate root rename/delete/chmod/mkdir operations are not covered
by this copy-specific change. Device validation on supported root managers
and Android/OEM storage implementations is still required.
