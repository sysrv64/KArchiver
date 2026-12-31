# Molt operation lock

Molt has one active private write-ahead log (WAL). All production engine
operations that extract, resume, activate a saved recovery, roll back, discard,
or quarantine must first hold the process-local exclusive operation lease and
then the operating system's exclusive lock on the WAL's private
`low-space-zip.operation.lock` file. Pending/conflict status and recovery-list
readers take shared leases. The shared JVM lease avoids overlapping Java file
locks and unnecessary descriptor opens while another local reader is active.
The marker is internal infrastructure: it must not be independently opened
or closed by another subsystem in the same process while a lease is held.
The platform file-channel lock is cooperative and process-associated.

The marker is zero bytes and remains in the private no-backup directory
between operations; it is infrastructure, not a pending recovery record. Never
delete it as part of journal cleanup or as a way of bypassing busy status.
Android checks the opened descriptor and the canonical name for matching
regular-file, single-link, owner/mode and device/inode identity. No archive or
output bytes are changed by lock admission. The lock is reserved against
Molt archive payloads and normal file-manager mutations of its path.

The operating system releases the lock when a process dies. That does not
mean a crash has completed a cut: the existing authenticated recovery records,
source identity checks, source-specific advisory locks, output durability and
verification still determine whether a run may resume. This is cooperation
between app processes sharing the same private WAL, not a defence against
external writers (including root) who ignore the protocol. The host JVM tests
exercise real separate-process locks, not Android device behaviour.
