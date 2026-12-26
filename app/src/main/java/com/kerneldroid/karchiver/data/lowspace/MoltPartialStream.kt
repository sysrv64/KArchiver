package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.RustBridge
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

/**
 * Standalone checked-frame profile: retain an independently valid
 * stream prefix and write independently checked suffix ranges into one private
 * sparse stage. The final output name is never opened before full verification.
 */
internal class MoltPartialStream(
    private val wal: MoltPartialJournal,
    private val ledger: MoltStageLedger,
    private val guard: LowSpaceZipJournal,
    private val limits: LowSpaceLimits,
    private val free: (File) -> Long,
    private val progress: (LowSpaceProgress) -> Unit,
    private val canceled: () -> Boolean,
    private val observer: ((List<File>) -> Unit)?
) {
    private fun fail(reason: LowSpaceFailure, text: String): Nothing = throw LowSpaceException(reason, text)
    private fun checkCancel() { if (canceled()) fail(LowSpaceFailure.CANCELLED, "Partial stream paused") }
    private fun absent(f: File) = Files.notExists(f.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun requireAbsent(f: File) { if (!absent(f)) fail(LowSpaceFailure.OVERWRITE_CONFLICT, "Output exists: ${f.name}") }

    fun start(source: LowSpaceArchiveAccess, dest: File, frame: MoltFrame, delete: Boolean,
              kind: LowSpaceFormatKind = LowSpaceFormatKind.GZIP): LowSpaceRunResult {
        val marker = checkNotNull(MoltFrame.trailer(kind))
        val sourceFile = source.archive
        val target = File(dest, sourceFile.name.substringBeforeLast('.'))
        guard.requirePayloadPath(target)
        requireAbsent(target)
        val parent = parentIdentity(dest)
        if (parent.device != source.device) fail(LowSpaceFailure.DIFFERENT_VOLUME, "Partial stream requires shared volume")
        if (source.tryExclusiveLock()!=LowSpaceAdvisoryLock.ACQUIRED)
            fail(LowSpaceFailure.JOB_PENDING,"Cannot exclusively lock partial stream source")
        requireSource(source, sourceFile, source.identity, source.length)
        if (!eligible(frame, source, kind))
            fail(LowSpaceFailure.UNSUPPORTED_METHOD, "Independent checked frames no longer proved")
        if (!denseSource(sourceFile,source.identity,source.length))
            fail(LowSpaceFailure.UNSUPPORTED_METHOD,"Source allocation is sparse or unavailable")
        // Actual no-clobber rename and sparse allocation capability on this
        // destination; no copy fallback after the source suffix is retired.
        if (!probeDestination(dest, parent)) fail(LowSpaceFailure.UNSUPPORTED_METHOD, "Storage cannot prove sparse staging and no-clobber rename")
        val before = LowSpaceZipFormat.readBytes(source, 0, marker.size)
        val frames = frame.frameRestarts.mapIndexed { i, restart ->
            checkCancel()
            val packedEnd = frame.frameRestarts.getOrNull(i+1)?.packedOffset ?: source.length
            val end = frame.frameRestarts.getOrNull(i+1)?.decodedOffset ?: frame.length
            val slice = Slice(source, restart.packedOffset, packedEnd)
            MoltFrame.decode(kind, slice, limits, canceled).use { decoded ->
                if (decoded.length != end - restart.decodedOffset || decoded.frameRestarts.size != 1)
                    fail(LowSpaceFailure.VERIFY_FAILED, "Compressed frame restart preflight mismatch")
                MoltPartialJournal.Frame(restart.packedOffset, packedEnd, restart.decodedOffset, end,
                    decoded.packedDigest, decoded.decodedDigest)
            }
        }
        if (hash(source,0,source.length) != frame.packedDigest) fail(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream changed after restart preflight")
        val record = wal.save(MoltPartialJournal.Record(sourceFile, dest, source.identity, parent.toString(),
            sha256Hex(UUID.randomUUID().toString().toByteArray()), null, MoltPartialJournal.Phase.CREATE,
            frames.size, delete, frame.decodedDigest, before, frames, source.sourceModifiedMillis(), kind = kind))
        return execute(record,source)
    }

    fun resume(record: MoltPartialJournal.Record, expectedArchive: File?, expectedDest: File?, expectedGeneration: String?,
               expectedIdentity: String?): LowSpaceRunResult {
        if (expectedGeneration!=null && expectedGeneration!=record.generation ||
            expectedArchive!=null && expectedArchive.canonicalFile!=record.archive ||
            expectedDest!=null && expectedDest.canonicalFile!=record.dest ||
            expectedIdentity!=null && record.sourceId!=expectedIdentity)
            fail(LowSpaceFailure.SOURCE_CHANGED, "Partial stream selection changed")
        validatePaths(record)
        if (record.phase==MoltPartialJournal.Phase.DELETE && absent(record.archive)) return execute(record,null)
        return openDirectLowSpaceArchive(record.archive,true,record.sourceId).use { execute(record,it) }
    }

    /** Only an *untouched* active ftruncate intent can be rolled back;
     * this returns to the previous partial checkpoint, never forfeits it. */
    fun rollback(record:MoltPartialJournal.Record, archive:File, dest:File, generation:String?):LowSpaceRecoveryResult {
        if(record.phase!=MoltPartialJournal.Phase.CUT || archive.canonicalFile!=record.archive ||
            dest.canonicalFile!=record.dest || generation!=null && generation!=record.generation)
            fail(LowSpaceFailure.SOURCE_CHANGED,"Only an untouched partial cut can be rolled back")
        validatePaths(record)
        openDirectLowSpaceArchive(record.archive,true,record.sourceId).use { src ->
            if (src.tryExclusiveLock()!=LowSpaceAdvisoryLock.ACQUIRED) fail(LowSpaceFailure.JOB_PENDING,"Cannot lock partial source for rollback")
            verifySource(record,src,record.remaining)
            verifyMemberProof(record.kind,src,record.frames[record.remaining-1])
            verifyStage(record,ticket(record),record.remaining-1)
            wal.save(record.copy(phase=MoltPartialJournal.Phase.READY))
        }
        return LowSpaceRecoveryResult.RolledBack
    }

    /** No retired source byte may depend on the discarded stage. */
    fun discardInitial(record:MoltPartialJournal.Record, archive:File, generation:String?) {
        if(record.remaining!=record.frames.size ||
            record.phase !in listOf(MoltPartialJournal.Phase.CREATE,MoltPartialJournal.Phase.READY,MoltPartialJournal.Phase.CUT) ||
            archive.canonicalFile!=record.archive || generation!=null && generation!=record.generation)
            fail(LowSpaceFailure.JOB_PENDING,"Partial output contains retired bytes; resume instead")
        validatePaths(record)
        openDirectLowSpaceArchive(record.archive,true,record.sourceId).use { src ->
            if (src.tryExclusiveLock()!=LowSpaceAdvisoryLock.ACQUIRED) fail(LowSpaceFailure.JOB_PENDING,"Cannot lock partial source for discard")
            verifySource(record,src,record.frames.size)
            // Durable handoff *before* retiring the stage ticket. A crash
            // while cleaning CREATE can safely retry exact-scope reclaim.
            val clean = if(record.phase==MoltPartialJournal.Phase.CREATE) record
                else wal.save(record.copy(phase=MoltPartialJournal.Phase.CREATE,ticket=null))
            ledger.reclaim(clean.scope)
            verifySource(clean,src,clean.frames.size)
            wal.finish(clean)
        }
    }

    private fun validatePaths(r: MoltPartialJournal.Record) {
        guard.requirePayloadPath(r.archive); guard.requirePayloadPath(r.dest); guard.requirePayloadPath(r.target)
        r.stage?.let(guard::requirePayloadPath)
        if (r.archive.canonicalFile!=r.archive || r.dest.canonicalFile!=r.dest ||
            r.target.parentFile!=r.dest || parentIdentity(r.dest).toString()!=r.parentId)
            fail(LowSpaceFailure.SOURCE_CHANGED, "Partial recovery paths changed")
    }

    private fun execute(initial: MoltPartialJournal.Record, access: LowSpaceArchiveAccess?): LowSpaceRunResult {
        var r = initial
        val marker = checkNotNull(MoltFrame.trailer(r.kind))
        fun report(phase: LowSpacePhase) {
            val pending=r.pending()
            progress(LowSpaceProgress(phase=phase,currentEntry=r.target.name,filesDone=pending.filesDone,filesTotal=1,
                bytesDone=pending.bytesDone,bytesTotal=r.total,currentArchiveSize=access?.length ?: 0L,
                reclaimedBytes=r.sourceSize-(access?.length ?: 0L),availableBytes=free(r.dest)))
        }
        try {
            validatePaths(r)
            wal.ensurePresence(r.token)
            if (access!=null) {
                if (access.tryExclusiveLock()!=LowSpaceAdvisoryLock.ACQUIRED) fail(LowSpaceFailure.JOB_PENDING,"Cannot exclusively lock partial stream source")
                if (access.device != parentIdentity(r.dest).device) fail(LowSpaceFailure.DIFFERENT_VOLUME,"Partial stream volume changed")
            }
            report(LowSpacePhase.RECOVERING)
            while (true) {
                checkCancel()
                validatePaths(r)
                when (r.phase) {
                    MoltPartialJournal.Phase.CREATE -> {
                        val src=checkNotNull(access)
                        verifySource(r,src,r.frames.size)
                        requireAbsent(r.target)
                        if (!probeDestination(r.dest,parentIdentity(r.dest))) fail(LowSpaceFailure.UNSUPPORTED_METHOD,"Partial stage storage unavailable")
                        ledger.reclaim(r.scope)
                        val stage=ledger.create(r.scope,r.target,r.total)
                        stage.channel.close()
                        val ticket=stage.ticket
                        if (allocated(ticket.file,ticket.identity)>128*1024L ||
                            parentIdentity(r.dest).toString()!=r.parentId) {
                            ledger.abort(ticket)
                            fail(LowSpaceFailure.INSUFFICIENT_SPACE,"Sparse staging allocation not proven")
                        }
                        r=wal.save(r.copy(ticket=ticket.id,phase=MoltPartialJournal.Phase.READY))
                    }
                    MoltPartialJournal.Phase.READY -> {
                        val src=checkNotNull(access)
                        val ticket=ticket(r)
                        verifySource(r,src,r.remaining)
                        requireAbsent(r.target)
                        verifyStage(r,ticket,r.remaining)
                        val part=r.frames[r.remaining-1]
                        val unit=allocationUnit(r.dest)
                        report(LowSpacePhase.EXTRACTING)
                        ledger.withOwnedFile(ticket,true) { stage ->
                            val existing=ByteArray(256*1024)
                            try {
                                var offset=part.start
                                MoltFrame.decode(r.kind,Slice(src,part.packedStart,part.packedEnd),limits,canceled) { bytes,at,n ->
                                    if (n>part.end-offset || n>existing.size) fail(LowSpaceFailure.SOURCE_CHANGED,"Compressed frame length changed")
                                    // Reuse exact already-written chunks after a
                                    // staging crash. Unwritten ranges are never
                                    // credited merely from sparse logical size.
                                    stage.readFully(offset,existing,0,n)
                                    if ((0 until n).any { existing[it]!=bytes[at+it] }) {
                                        val allocation=MoltPartialAllocation.range(offset,offset+n,unit)
                                        if (free(r.dest)<reserve(r.sourceSize)+allocation+2*unit)
                                            fail(LowSpaceFailure.INSUFFICIENT_SPACE,"Not enough space for next partial stream chunk")
                                        stage.writeFully(offset,bytes,at,n)
                                    }
                                    offset+=n
                                }.use { decoded ->
                                    if (offset!=part.end || decoded.packedDigest!=part.packedSha || decoded.decodedDigest!=part.decodedSha)
                                        fail(LowSpaceFailure.SOURCE_CHANGED,"Compressed frame changed while staging")
                                }
                                stage.sync()
                                if (!stage.verifyNamedSource() || hash(stage,part.start,part.end)!=part.decodedSha)
                                    fail(LowSpaceFailure.VERIFY_FAILED,"Partial output range failed readback")
                            } finally { existing.fill(0) }
                        }
                        verifyStage(r,ticket,r.remaining-1)
                        verifySource(r,src,r.remaining)
                        checkCancel()
                        r=wal.save(r.copy(phase=if(r.remaining==1) MoltPartialJournal.Phase.PUBLISH else MoltPartialJournal.Phase.CUT))
                    }
                    MoltPartialJournal.Phase.CUT -> {
                        val src=checkNotNull(access); val ticket=ticket(r)
                        requireAbsent(r.target)
                        val old=r.frames[r.remaining-1].packedEnd; val next=r.frames[r.remaining-2].packedEnd
                        verifyStage(r,ticket,r.remaining-1)
                        if (src.length==old) {
                            verifySource(r,src,r.remaining)
                            verifyMemberProof(r.kind,src,r.frames[r.remaining-1])
                            report(LowSpacePhase.SHRINKING)
                            // Progress is an external callback. Reprove both
                            // sides *after* it and immediately before truncation.
                            verifyStage(r,ticket,r.remaining-1, durable = true)
                            verifySource(r,src,r.remaining)
                            requireAbsent(r.target)
                            src.truncate(next); src.sync()
                        } else if (src.length!=next) fail(LowSpaceFailure.SOURCE_CHANGED,"Unexpected stream truncation geometry")
                        verifySource(r,src,r.remaining-1)
                        verifyStage(r,ticket,r.remaining-1)
                        r=wal.save(r.copy(phase=MoltPartialJournal.Phase.READY,remaining=r.remaining-1))
                    }
                    MoltPartialJournal.Phase.PUBLISH -> {
                        val src=checkNotNull(access); val ticket=ticket(r)
                        verifySource(r,src,1)
                        verifyMemberProof(r.kind,src,r.frames[0])
                        if (!absent(ticket.file)) {
                            requireAbsent(r.target)
                            val stageLength=ticket.file.length()
                            if (stageLength==ticket.length+MoltStageLedger.MARKER_BYTES) {
                                verifyStage(r,ticket,0)
                                ledger.preparePublish(ticket,r.fullSha,r.modified)
                            }
                            // A crash after marker removal is recoverable: only
                            // the exact stage inode and full verified hash suffice.
                            verifyFile(ticket.file,ticket.identity.toString(),r.total,r.fullSha)
                            validatePaths(r); requireAbsent(r.target)
                            if (RustBridge.lowspaceRenameNoReplace(ticket.file.path,r.target.path)!=0)
                                fail(LowSpaceFailure.OVERWRITE_CONFLICT,"Atomic partial publication unavailable or destination exists")
                        }
                        // A crash may have completed the rename but not the
                        // destination directory sync. Both the fresh rename
                        // and the already-published replay must reprove and
                        // durably sync the exact output before CLEANUP.
                        verifyFinal(r,ticket)
                        r=wal.save(r.copy(phase=MoltPartialJournal.Phase.CLEANUP))
                        observer?.let { runCatching { it(listOf(r.target)) } }
                    }
                    MoltPartialJournal.Phase.CLEANUP -> {
                        val src=checkNotNull(access); val ticket=ticket(r)
                        verifyFinal(r,ticket)
                        report(LowSpacePhase.CLEANING)
                        val old=r.frames[0].packedEnd
                        if (src.length==old) {
                            requireSource(src,r.archive,r.sourceId,old)
                            val window=LowSpaceZipFormat.readBytes(src,0,marker.size)
                            if (window.indices.any { window[it]!=marker[it] && window[it]!=r.firstBefore[it] })
                                fail(LowSpaceFailure.SOURCE_CHANGED,"Unexpected torn final stream marker")
                            val digest=sha256Digest()
                            digest.update(r.firstBefore)
                            hashInto(src,marker.size.toLong(),old,digest)
                            if (digest.digest().toHex()!=r.frames[0].packedSha) fail(LowSpaceFailure.SOURCE_CHANGED,"Original first compressed frame changed")
                            val original = object : RandomAccessSource {
                                override val length get() = old
                                override fun readFully(offset:Long,buffer:ByteArray,dstOffset:Int,count:Int) {
                                    src.readFully(offset,buffer,dstOffset,count)
                                    val n=minOf(count.toLong(),(r.firstBefore.size-offset).coerceAtLeast(0)).toInt()
                                    if(n>0) r.firstBefore.copyInto(buffer,dstOffset,offset.toInt(),offset.toInt()+n)
                                }
                                override fun close()=Unit
                            }
                            verifyMemberProof(r.kind,original,r.frames[0])
                            verifyFinal(r,ticket)
                            requireSource(src,r.archive,r.sourceId,old)
                            // Only the exact old/new window and original suffix
                            // can be replayed, with the complete output already durable.
                            src.writeFully(0,marker,0,marker.size); src.sync()
                            if (!src.verifyNamedSource() || !LowSpaceZipFormat.readBytes(src,0,marker.size).contentEquals(marker))
                                fail(LowSpaceFailure.SOURCE_CHANGED,"Final marker write changed")
                            val recheck=sha256Digest(); recheck.update(r.firstBefore)
                            hashInto(src,marker.size.toLong(),old,recheck)
                            if (recheck.digest().toHex()!=r.frames[0].packedSha) fail(LowSpaceFailure.SOURCE_CHANGED,"Final stream tail changed")
                            verifyFinal(r,ticket)
                            src.truncate(marker.size.toLong()); src.sync()
                        }
                        verifyEmpty(r,src); verifyFinal(r,ticket); fsyncDir(r.dest)
                        if (r.delete) r=wal.save(r.copy(phase=MoltPartialJournal.Phase.DELETE))
                        else return finish(r,ticket,false)
                    }
                    MoltPartialJournal.Phase.DELETE -> {
                        val ticket=ticket(r); verifyFinal(r,ticket)
                        if (!absent(r.archive)) {
                            val src=checkNotNull(access); verifyEmpty(r,src)
                            if (!r.archive.delete()) fail(LowSpaceFailure.IO_ERROR,"Cannot delete verified empty stream")
                        }
                        fsyncDir(checkNotNull(r.archive.parentFile)); verifyFinal(r,ticket)
                        return finish(r,ticket,true)
                    }
                }
            }
        } catch(e: LowSpaceException) {
            runCatching { report(if(e.failure==LowSpaceFailure.CANCELLED) LowSpacePhase.PAUSED else LowSpacePhase.FAILED) }
            return if(e.failure==LowSpaceFailure.CANCELLED) LowSpaceRunResult.Paused(r.pending().filesDone,1,r.sourceSize-(access?.length ?: 0L))
                else LowSpaceRunResult.Failed(e.failure,e.message)
        } catch(e: Exception) {
            return LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR,e.message)
        }
    }

    private fun finish(r: MoltPartialJournal.Record,ticket: MoltStageLedger.Ticket,deleted:Boolean): LowSpaceRunResult {
        verifyFinal(r,ticket)
        wal.finish(r)
        runCatching { ledger.forgetPublished(ticket) }
        val left=if(deleted) 0L else checkNotNull(MoltFrame.trailer(r.kind)).size.toLong()
        progress(LowSpaceProgress(LowSpacePhase.COMPLETED,r.target.name,1,1,r.total,r.total,left,r.sourceSize-left,free(r.dest)))
        return LowSpaceRunResult.Completed(1,r.total,r.sourceSize-left,deleted)
    }
    private fun ticket(r: MoltPartialJournal.Record) = ledger.partialTicket(checkNotNull(r.ticket),r.scope,r.target)
    private fun verifyEmpty(r: MoltPartialJournal.Record,src: LowSpaceArchiveAccess) {
        val marker = checkNotNull(MoltFrame.trailer(r.kind))
        requireSource(src,r.archive,r.sourceId,marker.size.toLong())
        if (!LowSpaceZipFormat.readBytes(src,0,marker.size).contentEquals(marker)) fail(LowSpaceFailure.SOURCE_CHANGED,"Empty stream changed")
    }
    private fun verifyFinal(r: MoltPartialJournal.Record,ticket: MoltStageLedger.Ticket) {
        validatePaths(r)
        requireAbsent(ticket.file)
        openDirectLowSpaceArchive(r.target,true,ticket.identity.toString()).use { output ->
            if (output.length!=r.total || hash(output,0,r.total)!=r.fullSha)
                fail(LowSpaceFailure.VERIFY_FAILED,"Published output identity or digest changed")
            for(f in r.frames) if(hash(output,f.start,f.end)!=f.decodedSha)
                fail(LowSpaceFailure.VERIFY_FAILED,"Published output range changed")
            output.sync()
            if (!output.verifyNamedSource()) fail(LowSpaceFailure.SOURCE_CHANGED,"Published output identity changed")
        }
        fsyncDir(r.dest)
        validatePaths(r)
    }
    private fun verifyMemberProof(kind:LowSpaceFormatKind,source:RandomAccessSource,frame:MoltPartialJournal.Frame) {
        if (!checkedFrame(kind,source,frame.packedStart))
            fail(LowSpaceFailure.VERIFY_FAILED,"Partial WAL member checksum profile changed")
        MoltFrame.decode(kind,Slice(source,frame.packedStart,frame.packedEnd),limits,canceled).use { proof ->
            if(proof.length!=frame.end-frame.start || proof.packedDigest!=frame.packedSha || proof.decodedDigest!=frame.decodedSha ||
                proof.frameRestarts.size!=1) fail(LowSpaceFailure.VERIFY_FAILED,"Partial WAL member proof does not match original bytes")
        }
    }
    private fun verifyFile(file:File,id:String,length:Long,sha:String) {
        openDirectLowSpaceArchive(file,false,id).use { src ->
            if (src.length!=length || hash(src,0,length)!=sha || !src.verifyNamedSource())
                fail(LowSpaceFailure.VERIFY_FAILED,"Partial output identity or digest changed")
        }
    }
    private fun verifyStage(r:MoltPartialJournal.Record,ticket:MoltStageLedger.Ticket,from:Int,durable:Boolean=false) {
        ledger.withOwnedFile(ticket,durable) { stage ->
            for (i in from until r.frames.size) {
                val f=r.frames[i]
                if (hash(stage,f.start,f.end)!=f.decodedSha) fail(LowSpaceFailure.VERIFY_FAILED,"Durable partial range changed")
            }
            if (durable) stage.sync()
            if (!stage.verifyNamedSource()) fail(LowSpaceFailure.SOURCE_CHANGED,"Partial stage changed")
        }
        if (durable) {
            fsyncDir(r.dest)
            validatePaths(r)
        }
    }
    private fun requireSource(src:LowSpaceArchiveAccess,file:File,id:String,length:Long) {
        if(src.archive!=file || src.identity!=id || src.length!=length || !src.verifyNamedSource())
            fail(LowSpaceFailure.SOURCE_CHANGED,"Partial stream source changed")
    }
    private fun verifySource(r:MoltPartialJournal.Record,src:LowSpaceArchiveAccess,count:Int) {
        val length=r.frames[count-1].packedEnd
        requireSource(src,r.archive,r.sourceId,length)
        for (f in r.frames.take(count)) if(hash(src,f.packedStart,f.packedEnd)!=f.packedSha)
            fail(LowSpaceFailure.SOURCE_CHANGED,"Retained compressed frame changed")
        requireSource(src,r.archive,r.sourceId,length)
    }
    private fun hash(src:RandomAccessSource,start:Long,end:Long):String =
        sha256Digest().also { hashInto(src,start,end,it) }.digest().toHex()
    private fun hashInto(src:RandomAccessSource,start:Long,end:Long,digest:java.security.MessageDigest) {
        val buf=ByteArray(65536)
        try { var at=start; while(at<end) {
            checkCancel(); val n=minOf(buf.size.toLong(),end-at).toInt()
            src.readFully(at,buf,0,n); digest.update(buf,0,n); at+=n
        } } finally { buf.fill(0) }
    }

    private class Slice(private val source:RandomAccessSource,private val begin:Long,private val end:Long):RandomAccessSource {
        override val length get()=end-begin
        override fun readFully(offset:Long,buffer:ByteArray,dstOffset:Int,count:Int) {
            if(offset<0 || count<0 || offset>length-count) throw java.io.EOFException("Compressed frame read outside extent")
            source.readFully(begin+offset,buffer,dstOffset,count)
        }
        override fun close()=Unit
    }

    companion object {
        /** Only frames with a payload checksum enter the destructive partial
         * profile. Ordinary extraction of unchecked Zstd/LZ4/XZ remains intact.
         * The native frame decoder has already proved complete boundaries; this
         * check does not infer a frame by scanning for a magic byte sequence. */
        private fun checkedFrame(kind:LowSpaceFormatKind,source:RandomAccessSource,at:Long):Boolean {
            val headerBytes = when (kind) {
                LowSpaceFormatKind.GZIP, LowSpaceFormatKind.BZIP2 -> return true
                LowSpaceFormatKind.XZ -> 8
                LowSpaceFormatKind.ZSTD, LowSpaceFormatKind.LZ4 -> 5
                else -> return false
            }
            if (at < 0 || at > source.length - headerBytes) return false
            val head = LowSpaceZipFormat.readBytes(source,at,headerBytes)
            return when (kind) {
                // XZ CRC32, CRC64 or SHA-256; not the unchecked stream profile.
                LowSpaceFormatKind.XZ -> (head[7].toInt() and 255) in setOf(1,4,10)
                LowSpaceFormatKind.ZSTD, LowSpaceFormatKind.LZ4 -> head[4].toInt() and 4 != 0
                else -> false
            }
        }
        fun eligible(frame:MoltFrame,source:RandomAccessSource,kind:LowSpaceFormatKind):Boolean {
            if (!kind.standaloneFrame) return false
            val packed=source.length
            val starts=frame.frameRestarts
            val marker=checkNotNull(MoltFrame.trailer(kind)).size
            return MoltPartialJournal.withinWork(packed,frame.length,starts.size) &&
                starts.zipWithNext().all { (a,b)->
                    b.packedOffset-a.packedOffset>marker && b.decodedOffset>a.decodedOffset
                } && packed-starts.last().packedOffset>marker && frame.length>starts.last().decodedOffset &&
                starts.all { checkedFrame(kind,source,it.packedOffset) }
        }
        private fun reserve(size:Long)=maxOf(16L*1024*1024,(size/100).coerceAtMost(64L*1024*1024))
        fun estimate(frame:MoltFrame,packed:Long,dest:File):Long {
            val unit=allocationUnit(dest)
            var peak=0L
            for(i in frame.frameRestarts.indices.reversed()) {
                val a=frame.frameRestarts[i]
                val end=frame.frameRestarts.getOrNull(i+1)
                // The sparse stage is populated as a contiguous suffix.
                // Include its marker and both unaligned block endpoints;
                // do not count a shared boundary block twice.
                val written=MoltPartialAllocation.range(a.decodedOffset,frame.length+MoltStageLedger.MARKER_BYTES,unit)
                val retired=MoltPartialAllocation.retired(packed,end?.packedOffset ?: packed,unit)
                peak=maxOf(peak,written-retired)
            }
            return reserve(packed)+peak+2*unit
        }

        // Measure the destination's reported unit each time rather than
        // persisting an assumed block size in the WAL. This remains an
        // advisory estimate: on filesystems without exclusive-allocation
        // proof, shared extents need not actually release the forecast space.
        private fun allocationUnit(dest:File):Long = runCatching {
            val existing=generateSequence(dest) { it.parentFile }.first { it.isDirectory }
            if (Build.VERSION.SDK_INT>0) {
                val stat=Os.statvfs(existing.path)
                MoltPartialAllocation.unit(stat.f_frsize,stat.f_bsize)
            } else {
                // Host SDK stubs do not provide statvfs; existing GNU stat
                // dependency supplies the same fundamental/transfer units.
                val p=ProcessBuilder("/usr/bin/stat","-f","-c","%S %s",existing.path).start()
                val values=p.inputStream.bufferedReader().use { it.readText().trim().split(' ').map(String::toLong) }
                if(p.waitFor()!=0 || values.size!=2) refuseSource()
                MoltPartialAllocation.unit(values[0],values[1])
            }
        }.getOrDefault(MoltPartialAllocation.DEFAULT_UNIT)
        private fun parentIdentity(f:File):DirectSourceIdentity {
            if(f.canonicalFile!=f) refuseSource()
            val id=if(Build.VERSION.SDK_INT>0) {
                val s=Os.lstat(f.path); if(!OsConstants.S_ISDIR(s.st_mode)) refuseSource()
                DirectSourceIdentity(s.st_dev,s.st_ino)
            } else {
                val s=Files.readAttributes(f.toPath(),"unix:dev,ino,isDirectory",LinkOption.NOFOLLOW_LINKS)
                if(s["isDirectory"]!=true) refuseSource()
                DirectSourceIdentity((s["dev"] as Number).toLong(),(s["ino"] as Number).toLong())
            }
            return id
        }
        /** The forecast is eligible only when the direct source reports both
         * full allocated backing and no interior SEEK_HOLE; actual available
         * space still gates writes (shared extents need not fund later cuts). */
        fun denseSource(f:File,identity:String,size:Long):Boolean = runCatching {
            val id=directNamedIdentity(f)
            if(id.toString()!=identity || f.length()!=size || allocated(f,id)<size) return@runCatching false
            val eof=if(Build.VERSION.SDK_INT>0) {
                val fd=Os.open(f.path,OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK,0)
                try {
                    val before=Os.fstat(fd)
                    if(before.directIdentity()!=id || before.st_size!=size) refuseSource()
                    // Linux SEEK_HOLE=4 (some API levels lack the named constant).
                    Os.lseek(fd,0L,4).also {
                        val after=Os.fstat(fd)
                        if(after.directIdentity()!=id || after.st_size!=size) refuseSource()
                    }
                } finally { Os.close(fd) }
            } else {
                val p=ProcessBuilder("/usr/bin/python3","-c",
                    "import os,sys; f=os.open(sys.argv[1],os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK); s=os.fstat(f); assert str(s.st_dev)+':'+str(s.st_ino)==sys.argv[2] and s.st_nlink==1 and s.st_size==int(sys.argv[3]); print(os.lseek(f,0,os.SEEK_HOLE)); os.close(f)",
                    f.path,identity,size.toString()).start()
                val n=p.inputStream.bufferedReader().use { it.readText().trim().toLong() }
                if(p.waitFor()!=0) refuseSource()
                n
            }
            eof==size && directNamedIdentity(f)==id && f.length()==size
        }.getOrDefault(false)

        private fun allocated(f:File,id:DirectSourceIdentity):Long {
            if(directNamedIdentity(f)!=id) refuseSource()
            val result=if(Build.VERSION.SDK_INT>0) Math.multiplyExact(Os.lstat(f.path).st_blocks,512L)
            else {
                // The SDK-stub JVM harness has no stat(2) bridge.
                val p=ProcessBuilder("/usr/bin/stat","-c","%b",f.path).start()
                val n=p.inputStream.bufferedReader().use { it.readText().trim().toLong() }
                if(p.waitFor()!=0) refuseSource()
                Math.multiplyExact(n,512L)
            }
            if(directNamedIdentity(f)!=id || result<0) refuseSource()
            return result
        }
        private fun probeDestination(dest:File,parent:DirectSourceIdentity):Boolean {
            val names=ArrayList<Pair<File,DirectSourceIdentity>>()
            try {
                val first=Files.createTempFile(dest.toPath(),".karchiver-probe-",".tmp").toFile()
                val firstId=directNamedIdentity(first); names+=first to firstId
                val other=Files.createTempFile(dest.toPath(),".karchiver-probe-",".tmp").toFile()
                val otherId=directNamedIdentity(other); names+=other to otherId
                openDirectLowSpaceArchive(first,true,firstId.toString()).use { p -> p.writeFully(4L*1024*1024,byteArrayOf(1),0,1); p.sync() }
                if(allocated(first,firstId)>128*1024L ||
                    RustBridge.lowspaceRenameNoReplace(first.path,other.path)!=1 ||
                    directNamedIdentity(first)!=firstId || directNamedIdentity(other)!=otherId) return false
                val next=File(dest,".karchiver-probe-${UUID.randomUUID()}.tmp")
                if(!Files.notExists(next.toPath(),LinkOption.NOFOLLOW_LINKS)) return false
                if(RustBridge.lowspaceRenameNoReplace(first.path,next.path)!=0)return false
                names+=next to firstId
                return directNamedIdentity(next)==firstId && parentIdentity(dest)==parent
            } catch(_:Exception) { return false }
            finally {
                for((f,id) in names) runCatching { if(directNamedIdentity(f)==id) Files.delete(f.toPath()) }
                runCatching { fsyncDir(dest) }
            }
        }
    }
}
