package com.photosearch.faces

import kotlinx.coroutines.ensureActive

import android.content.Context
import android.graphics.Bitmap
import com.photosearch.data.FaceAssignmentEntity
import com.photosearch.data.FaceEntity
import com.photosearch.data.FaceRejectEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.AppLogger
import com.photosearch.utils.DbBackup
import androidx.room.withTransaction
import com.photosearch.utils.IndexPrefs
import com.photosearch.utils.Limits
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-wide face index: detection/embedding (FaceEngine), incremental clustering (FaceClustering) and
 * all person edits (name, merge preview, remove/move, reclassify preview). One Mutex serialises the worker
 * and the People screen.
 *
 * v1.0.16 changes:
 * - Per-face assignment provenance stored in face_assignments DB table; log file gets summary counts only.
 * - FACE_BASELINE_STATS logged on cluster load / baseline check.
 * - Naming a person no longer auto-merges look-alikes; instead planMergePreview / applyMergePreview lets the user confirm.
 * - Move-along faces are no longer added to face_rejects (FACE_MOVEALONG_NOT_REJECTED); only explicitly removed/picked faces are.
 * - 0.98 keep-existing-label rule removed; planReclassify / applyReclassify recomputes from user-confirmed faces only (with FACE_DB_BACKUP).
 */
class FaceIndex private constructor(private val context: Context) {

    companion object {
        @Volatile private var instance: FaceIndex? = null
        fun get(context: Context): FaceIndex =
            instance ?: synchronized(this) { instance ?: FaceIndex(context.applicationContext).also { instance = it } }

        /** v1.0.18: Clears in-memory clustering cache after a DB restore so FaceIndex never uses stale state. */
        fun resetCacheIfInitialized() {
            instance?.resetCacheNow()
        }

        /** Intersection-over-Union of an existing face box and a newly detected face box (0..1). */
        fun boxIoU(a: FaceEntity, f: DetectedFace): Float {
            val interL = max(a.boxLeft, f.left)
            val interT = max(a.boxTop, f.top)
            val interR = min(a.boxRight, f.right)
            val interB = min(a.boxBottom, f.bottom)
            val interW = max(0f, interR - interL)
            val interH = max(0f, interB - interT)
            val interArea = interW * interH
            if (interArea <= 0f) return 0f
            val areaA = max(0f, a.boxRight - a.boxLeft) * max(0f, a.boxBottom - a.boxTop)
            val areaB = max(0f, f.right - f.left) * max(0f, f.bottom - f.top)
            val union = areaA + areaB - interArea
            return if (union <= 0f) 0f else interArea / union
        }

        /** One accepted 1:1 pair of the reindex matching. */
        data class FaceMatch(val old: FaceEntity, val detIndex: Int, val iou: Float)

        /**
         * v1.0.19: 1:1 matching of ALL [oldFaces] of one photo to [detected] by IoU only.
         * Pairs are taken in descending IoU order (greedy; ties -> lower old index, then lower detection index),
         * each old face and each detection is used at most once, and a pair is accepted only if
         * IoU >= [minIoU] ([Limits.FACE_REINDEX_MATCH_MIN_IOU]). The v1.0.18 center-distance fallback is removed:
         * it could give a confirmed face's name to a neighbour standing next to it.
         * Returns detIndex -> FaceMatch.
         */
        fun matchOldToDetected(
            oldFaces: List<FaceEntity>,
            detected: List<DetectedFace>,
            minIoU: Float = Limits.FACE_REINDEX_MATCH_MIN_IOU
        ): Map<Int, FaceMatch> {
            data class PairScore(val oldIdx: Int, val detIdx: Int, val iou: Float)
            val pairs = ArrayList<PairScore>()
            for (oi in oldFaces.indices) {
                for (di in detected.indices) {
                    val iou = boxIoU(oldFaces[oi], detected[di])
                    if (iou >= minIoU) pairs.add(PairScore(oi, di, iou))
                }
            }
            pairs.sortWith(compareByDescending<PairScore> { it.iou }.thenBy { it.oldIdx }.thenBy { it.detIdx })
            val usedOld = HashSet<Int>()
            val usedDet = HashSet<Int>()
            val result = LinkedHashMap<Int, FaceMatch>()
            for (p in pairs) {
                if (p.oldIdx in usedOld || p.detIdx in usedDet) continue
                usedOld.add(p.oldIdx)
                usedDet.add(p.detIdx)
                result[p.detIdx] = FaceMatch(oldFaces[p.oldIdx], p.detIdx, p.iou)
            }
            return result
        }
    }

    /** v1.0.18: Always resolve live DB singleton (never cache a closed Room instance across restore). */
    private val db get() = PhotoDatabase.getInstance(context)

    fun resetCacheNow() {
        anchorPrefs().edit().remove("last").remove("history").apply()
        clustering = null
        inCache.clear()
        cacheGen = -1
        reindexRevision++
    }

    private suspend fun <T> runInTransaction(block: suspend () -> T): T {
        return try {
            db.withTransaction { block() }
        } catch (t: Throwable) {
            // If a DB transaction rolls back, drop in-memory cache so next call reloads cleanly from DB.
            clustering = null
            inCache.clear()
            throw t
        }
    }
    private val dao get() = db.faceDao()
    val engine by lazy { FaceEngine(context) }
    private val mutex = Mutex()
    private var clustering: FaceClustering? = null
    private var cacheGen = -1
    private val inCache = HashSet<Long>()
    private var reindexRevision = 0L

    private suspend fun clusters(): FaceClustering {
        val gen = IndexPrefs.targetGen(context)
        clustering?.let { if (cacheGen == gen) return it }
        val t0 = System.currentTimeMillis()
        val c = FaceClustering()
        inCache.clear()
        val persons = dao.getAllPersons()
        val named = persons.filter { it.name != null && it.unsorted == 0 }.map { it.id }.toHashSet()
        val bucket = persons.filter { it.unsorted == 1 }.map { it.id }.toHashSet()
        val rows = dao.getAllFaceEmbeddings()
        rows.filter { it.orphaned == 0 && it.aligned == 1 && it.personId !in bucket && (it.personId in named || it.confirmed == 1 || it.photoGen >= gen) }
            .groupBy { it.personId }
            .forEach { (pid, rs) ->
                c.put(pid, pid in named, rs.map { FaceClustering.fromBytes(it.embedding) })
                rs.forEach { inCache.add(it.id) }
            }
        val rejects = dao.getAllRejects()
        rejects.groupBy { it.personId }.forEach { (pid, rs) -> c.setRejects(pid, rs.map { FaceClustering.fromBytes(it.embedding) }) }
        val sourceCounts = dao.getLatestAssignmentSourceCounts().joinToString(",") { "${it.source}=${it.count}" }
        val samePhotoDup = dao.countSamePhotoDuplicatePersons()
        val alignedCount = rows.count { it.aligned == 1 }
        val confirmedCount = rows.count { it.confirmed == 1 }
        val unnamedCount = persons.count { it.name == null && it.unsorted == 0 }
        AppLogger.i(
            "FaceIndex",
            "FACE_BASELINE_STATS: faces=${rows.size} (aligned=$alignedCount, unaligned=${rows.size - alignedCount}, confirmed=$confirmedCount), " +
                "persons=${persons.size} (named=${named.size}, unnamed=$unnamedCount, unsorted=${bucket.size}), " +
                "clusters=${c.size} (inCache=${inCache.size}, gen=$gen), rejects=${rejects.size}, " +
                "samePhotoDup=$samePhotoDup, sources={$sourceCounts}, loadMs=${System.currentTimeMillis() - t0}"
        )
        clustering = c
        cacheGen = gen
        return c
    }

    /** Explicitly logs FACE_BASELINE_STATS on demand. */
    suspend fun logBaselineStats() = mutex.withLock {
        clustering = null
        clusters()
    }

    private suspend fun recordAssignment(
        faceId: Long,
        personId: Long,
        source: String,
        path: String,
        bestSim: Float? = null,
        secondBestSim: Float? = null,
        secondBestPersonId: Long? = null,
        now: Long = System.currentTimeMillis(),
        photoUri: String = "",
        boxLeft: Float? = null,
        boxTop: Float? = null,
        boxRight: Float? = null,
        boxBottom: Float? = null
    ) {
        dao.insertAssignment(
            FaceAssignmentEntity(
                faceId = faceId,
                personId = personId,
                source = source,
                path = path,
                bestSim = bestSim?.takeIf { !it.isNaN() },
                secondBestSim = secondBestSim?.takeIf { !it.isNaN() },
                secondBestPersonId = secondBestPersonId,
                createdAt = now,
                photoUri = photoUri,
                boxLeft = boxLeft,
                boxTop = boxTop,
                boxRight = boxRight,
                boxBottom = boxBottom
            )
        )
    }

    private suspend fun recordAssignmentForFace(
        f: FaceEntity,
        personId: Long,
        source: String,
        path: String,
        bestSim: Float? = null,
        secondBestSim: Float? = null,
        secondBestPersonId: Long? = null,
        now: Long = System.currentTimeMillis()
    ) = recordAssignment(
        faceId = f.id,
        personId = personId,
        source = source,
        path = path,
        bestSim = bestSim,
        secondBestSim = secondBestSim,
        secondBestPersonId = secondBestPersonId,
        now = now,
        photoUri = f.photoUri,
        boxLeft = f.boxLeft,
        boxTop = f.boxTop,
        boxRight = f.boxRight,
        boxBottom = f.boxBottom
    )

    /** Adds every face of [personId] that is not yet counted (a person just got a name -> all its faces become evidence). */
    /**
     * v1.0.20: ONE shared filter for "this face counts as evidence" in every calculation (cluster cache / includeAll,
     * merge preview, move plan, remove plan, cleanup preview): aligned (eyes found) and not orphaned
     * (a confirmed face that was not re-detected is kept but never counted).
     */
    private fun isEvidence(f: FaceEntity): Boolean = f.aligned == 1 && f.orphaned == 0

    private fun logOrphansExcluded(where: String, faces: List<FaceEntity>) {
        val orphans = faces.filter { it.orphaned == 1 && it.aligned == 1 }
        if (orphans.isNotEmpty()) AppLogger.i("FaceIndex", "FACE_ORPHAN_EXCLUDED_FROM_CALC: $where skipped ${orphans.size} orphaned faces ${orphans.map { it.id }} (shared evidence filter)")
    }

    private suspend fun includeAll(c: FaceClustering, personId: Long) {
        val all = dao.getFacesForPerson(personId)
        logOrphansExcluded("includeAll person $personId", all)
        for (f in all) if (isEvidence(f) && inCache.add(f.id)) c.add(personId, FaceClustering.fromBytes(f.embedding))
    }

    private fun cacheSubtract(c: FaceClustering, f: FaceEntity) {
        if (inCache.remove(f.id)) c.subtract(f.personId, FaceClustering.fromBytes(f.embedding))
    }

    private suspend fun deleteIfEmptyUnnamed(personId: Long) {
        val p = dao.getPerson(personId) ?: return
        if (p.name == null && dao.countFacesForPerson(personId) == 0) {
            dao.deletePerson(personId)
            val gone = dao.deleteOrphanRejects()
            if (gone > 0) AppLogger.i("FaceIndex", "FACE_REJECT_DROPPED: $gone learned faces of person $personId dropped (unnamed person has no faces left)")
        }
    }

    private suspend fun isUnsorted(personId: Long) = dao.getPerson(personId)?.unsorted == 1

    /** The "자동 분류 안 됨" bucket (created on first use). */
    private suspend fun unsortedBucket(): Long {
        dao.getUnsortedPerson()?.let { return it.id }
        val id = dao.insertPerson(PersonEntity(createdAt = System.currentTimeMillis(), unsorted = 1))
        AppLogger.i("FaceIndex", "FACE_UNSORTED_BUCKET: created person $id for faces without eye landmarks (not grouped automatically)")
        return id
    }

    private fun sameBox(a: FaceEntity, f: DetectedFace) = a.boxLeft == f.left && a.boxTop == f.top && a.boxRight == f.right && a.boxBottom == f.bottom

    private suspend fun insertFace(uri: String, f: DetectedFace, personId: Long, now: Long, confirmed: Int = 0): Long =
        dao.insertFace(FaceEntity(photoUri = uri, boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom,
            embedding = FaceClustering.toBytes(f.embedding), personId = personId, createdAt = now, confirmed = confirmed, aligned = if (f.aligned) 1 else 0))

    /** Reloads what was learned for these people from the database into the in-memory clusters. */
    private suspend fun reloadRejects(c: FaceClustering, vararg personIds: Long) {
        for (pid in personIds.distinct()) c.setRejects(pid, dao.getRejectsForPerson(pid).map { FaceClustering.fromBytes(it.embedding) })
    }

    /** "[f] is not [personId]". Only faces aligned by the eyes are learned from (box crops are unreliable). */
    private suspend fun learnReject(c: FaceClustering, personId: Long, f: FaceEntity, now: Long): Boolean {
        if (f.aligned != 1) return false
        dao.insertReject(FaceRejectEntity(personId = personId, faceId = f.id, embedding = f.embedding, createdAt = now))
        c.addReject(personId, FaceClustering.fromBytes(f.embedding))
        return true
    }

    /** The user put [f] on [personId] by hand: forget "[f] is not [personId]" if it was learned before. */
    private suspend fun forgetReject(personId: Long, f: FaceEntity): Int {
        val ids = dao.getRejectsForPerson(personId).filter { it.faceId == f.id || it.embedding.contentEquals(f.embedding) }.map { it.id }
        if (ids.isNotEmpty()) dao.deleteRejects(ids)
        return ids.size
    }

    private suspend fun forgetOwnFaces(c: FaceClustering, personId: Long) {
        val own = dao.getFacesForPerson(personId)
        val ids = own.map { it.id }.toHashSet()
        val gone = dao.getRejectsForPerson(personId).filter { r -> r.faceId in ids || own.any { it.embedding.contentEquals(r.embedding) } }.map { it.id }
        if (gone.isEmpty()) return
        dao.deleteRejects(gone)
        reloadRejects(c, personId)
        AppLogger.i("FaceIndex", "FACE_REJECT_FORGOTTEN: person $personId: ${gone.size} learned faces are now its own faces (merged by the user) and were forgotten")
    }

    private fun learnedNote(c: FaceClustering, personId: Long) = "person $personId now remembers ${c.rejectCount(personId)} faces that are not them"

    /**
     * Replaces the faces of one photo: detect + embed (outside the lock, slow), then assign. Returns the
     * comma-separated names of the named people in the photo.
     */
    suspend fun indexFaces(uri: String, upright: Bitmap): String = assignFaces(uri, engine.detectAndEmbed(upright, uri))

    /** Assignment part of [indexFaces] (separate so it can be tested without the ML models). */
    suspend fun assignFaces(uri: String, detected: List<DetectedFace>): String = mutex.withLock {
        val c = clusters()
        val old = dao.getFacesForPhoto(uri)
        val now = System.currentTimeMillis()
        // v1.0.19: ALL old faces of this photo (confirmed incl. orphaned, and eligible unconfirmed) are matched
        // together, 1:1, by IoU only (no center distance, confirmed faces get no priority).
        val validPersons = dao.getAllPersons().associateBy { it.id }
        val confirmedOld = old.filter { it.confirmed == 1 && it.personId in validPersons }
        val unconfirmedOld = old.filter { it.confirmed == 0 }
        val eligibleUnconfirmed = unconfirmedOld.filter {
            val p = validPersons[it.personId]
            p != null && p.unsorted == 0
        }
        val candidates = confirmedOld + eligibleUnconfirmed
        val matches = matchOldToDetected(candidates, detected)
        val matchedOldIds = matches.values.map { it.old.id }.toHashSet()
        val confirmedMatches = matches.filterValues { it.old.confirmed == 1 }
        val unconfirmedMatches = matches.filterValues { it.old.confirmed == 0 }.mapValues { it.value.old }
        val unmatchedConfirmed = confirmedOld.filter { it.id !in matchedOldIds }
        val matchedUnconfirmedIds = unconfirmedMatches.values.map { it.id }.toHashSet()
        val toDeleteUnconfirmed = unconfirmedOld.filter { it.id !in matchedUnconfirmedIds }

        if (old.isNotEmpty() || detected.isNotEmpty()) {
            for (cand in candidates) {
                val m = matches.values.firstOrNull { it.old.id == cand.id }
                if (m != null) {
                    val det = detected[m.detIndex]
                    val sim = if (cand.aligned == 1 && det.aligned) FaceClustering.cosine(FaceClustering.fromBytes(cand.embedding), det.embedding) else Float.NaN
                    AppLogger.d(
                        "FaceIndex",
                        "FACE_REINDEX_MATCH: $uri old face ${cand.id} (person ${cand.personId}, confirmed=${cand.confirmed}, orphaned=${cand.orphaned}) -> detection ${m.detIndex} " +
                            "iou=${"%.3f".format(m.iou)} oldNewSim=${if (sim.isNaN()) "n/a" else "%.3f".format(sim)} (IoU-only 1:1, minIoU=${Limits.FACE_REINDEX_MATCH_MIN_IOU})"
                    )
                } else {
                    val bestIou = detected.maxOfOrNull { boxIoU(cand, it) } ?: 0f
                    AppLogger.d(
                        "FaceIndex",
                        "FACE_REINDEX_UNMATCHED: $uri old face ${cand.id} (person ${cand.personId}, confirmed=${cand.confirmed}, orphaned=${cand.orphaned}) " +
                            "bestIoU=${"%.3f".format(bestIou)} < minIoU=${Limits.FACE_REINDEX_MATCH_MIN_IOU} -> " +
                            if (cand.confirmed == 1) "keep as orphaned (never renamed onto a neighbour)" else "delete (unconfirmed)"
                    )
                }
            }
        }

        var unsorted = 0; var confirmedKept = 0; var confirmedOrphaned = 0
        var reindexKept = 0; var deferredMove = 0
        var autoAssign = 0; var joined = 0; var createdNew = 0; var rejectBlocked = 0
        var orphanReused = 0
        var unalignedKept = 0
        var existingAssignmentChanged = false

        runInTransaction {
            // 1. Update matched faces & insert brand-new detected faces
            for (di in detected.indices) {
                val f = detected[di]
                val keep = confirmedMatches[di]?.old
                if (keep != null) {
                    val prevSource = dao.getLatestAssignmentForFace(keep.id)?.source
                    val preservedSource = if (prevSource == "legacy_confirmed") "legacy_confirmed" else "manual"
                    val wasOrphan = keep.orphaned == 1
                    cacheSubtract(c, keep)
                    // In-place update keeps the faceId and writes the NEW box, embedding and aligned flag (orphaned -> 0).
                    dao.updateFaceGeometry(
                        faceId = keep.id,
                        left = f.left, top = f.top, right = f.right, bottom = f.bottom,
                        embedding = FaceClustering.toBytes(f.embedding),
                        aligned = if (f.aligned) 1 else 0
                    )
                    // Cluster mean now uses the new embedding (old one was subtracted above).
                    if (f.aligned && !isUnsorted(keep.personId)) { c.add(keep.personId, f.embedding); inCache.add(keep.id) }
                    recordAssignment(
                        keep.id, keep.personId, source = preservedSource, path = if (wasOrphan) "ORPHAN_REUSED" else "CONFIRMED_KEPT", now = now,
                        photoUri = uri, boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom
                    )
                    if (wasOrphan) {
                        orphanReused++
                        AppLogger.i("FaceIndex", "FACE_ORPHAN_REUSED: $uri orphaned confirmed face ${keep.id} (person ${keep.personId}) matched detection $di by IoU=${"%.3f".format(confirmedMatches[di]!!.iou)}; same row reused (orphaned=0), no duplicate")
                    }
                    confirmedKept++
                    continue
                }
                if (!f.aligned) {
                    // v1.0.20: a matched existing UNCONFIRMED face whose eyes were not found this time is updated in place
                    // (same row, same person, aligned=0) instead of leaving it and inserting a duplicate unsorted face.
                    val prevUnaligned = unconfirmedMatches[di]
                    if (prevUnaligned != null) {
                        cacheSubtract(c, prevUnaligned)
                        dao.updateFaceGeometry(
                            faceId = prevUnaligned.id,
                            left = f.left, top = f.top, right = f.right, bottom = f.bottom,
                            embedding = FaceClustering.toBytes(f.embedding),
                            aligned = 0
                        )
                        recordAssignment(
                            faceId = prevUnaligned.id, personId = prevUnaligned.personId, source = "reindex",
                            path = "REINDEX_UNALIGNED_KEPT", now = now, photoUri = uri,
                            boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom
                        )
                        unalignedKept++
                        AppLogger.i("FaceIndex", "FACE_REINDEX_UNALIGNED_UPDATED_IN_PLACE: $uri unconfirmed face ${prevUnaligned.id} (person ${prevUnaligned.personId}) matched detection $di by IoU=${"%.3f".format(matches[di]!!.iou)} but eyes not found this time; updated in place (aligned=0), no duplicate unsorted face")
                        continue
                    }
                    val bucket = unsortedBucket()
                    val newId = insertFace(uri, f, bucket, now)
                    recordAssignment(
                        newId, bucket, source = "auto", path = "UNSORTED", now = now,
                        photoUri = uri, boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom
                    )
                    unsorted++
                    continue
                }
                val prevUnconfirmed = unconfirmedMatches[di]
                if (prevUnconfirmed != null) {
                    cacheSubtract(c, prevUnconfirmed)
                    val d = c.decide(f.embedding)
                    if (d.rejectedClusterId != null) rejectBlocked++
                    if (d.clusterId != null && d.clusterId != prevUnconfirmed.personId) {
                        deferredMove++
                    }
                    dao.updateFaceGeometry(
                        faceId = prevUnconfirmed.id,
                        left = f.left, top = f.top, right = f.right, bottom = f.bottom,
                        embedding = FaceClustering.toBytes(f.embedding),
                        aligned = 1
                    )
                    c.add(prevUnconfirmed.personId, f.embedding)
                    inCache.add(prevUnconfirmed.id)
                    recordAssignment(
                        faceId = prevUnconfirmed.id,
                        personId = prevUnconfirmed.personId,
                        source = "reindex",
                        path = if (d.clusterId != null && d.clusterId != prevUnconfirmed.personId) "REINDEX_MOVE_DEFERRED" else "REINDEX_KEPT",
                        bestSim = d.bestSim,
                        secondBestSim = d.secondBestSim,
                        secondBestPersonId = d.secondBestClusterId,
                        now = now,
                        photoUri = uri,
                        boxLeft = f.left,
                        boxTop = f.top,
                        boxRight = f.right,
                        boxBottom = f.bottom
                    )
                    reindexKept++
                    continue
                }
                val d = c.decide(f.embedding)
                if (d.rejectedClusterId != null) rejectBlocked++
                val (personId, path) = when (d.kind) {
                    FaceClustering.Kind.AUTO_ASSIGN -> { autoAssign++; d.clusterId!! to "AUTO_ASSIGN" }
                    FaceClustering.Kind.JOIN -> { joined++; d.clusterId!! to "CLUSTER_JOIN" }
                    FaceClustering.Kind.NEW -> {
                        createdNew++
                        dao.insertPerson(PersonEntity(createdAt = now)) to "CLUSTER_NEW"
                    }
                }
                val newId = insertFace(uri, f, personId, now)
                c.add(personId, f.embedding)
                inCache.add(newId)
                recordAssignment(
                    faceId = newId,
                    personId = personId,
                    source = "auto",
                    path = path,
                    bestSim = d.bestSim,
                    secondBestSim = d.secondBestSim,
                    secondBestPersonId = d.secondBestClusterId,
                    now = now,
                    photoUri = uri,
                    boxLeft = f.left,
                    boxTop = f.top,
                    boxRight = f.right,
                    boxBottom = f.bottom
                )
            }

            // 2. NEVER delete unmatched user-confirmed faces: mark them orphaned, keep the row, but take them out of
            //    the clustering evidence so an orphan and a newly detected copy of the same face never both count.
            for (u in unmatchedConfirmed) {
                val prevSource = dao.getLatestAssignmentForFace(u.id)?.source
                val preservedSource = if (prevSource == "legacy_confirmed") "legacy_confirmed" else "manual"
                val wasInCache = inCache.contains(u.id)
                cacheSubtract(c, u)
                dao.markFaceOrphaned(u.id)
                recordAssignmentForFace(
                    f = u,
                    personId = u.personId,
                    source = preservedSource,
                    path = "CONFIRMED_KEPT_UNMATCHED",
                    now = now
                )
                confirmedOrphaned++
                AppLogger.i("FaceIndex", "FACE_ORPHAN_NOT_ANCHOR: $uri confirmed face ${u.id} (person ${u.personId}) not re-detected; kept as orphaned, excluded from anchors and cluster evidence (wasInCache=$wasInCache)")
            }
            if (confirmedOrphaned > 0) {
                AppLogger.w(
                    "FaceIndex",
                    "FACE_CONFIRMED_KEPT_UNMATCHED: $confirmedOrphaned user-confirmed faces in $uri had no IoU match " +
                        "(kept as orphaned, never deleted, not used as anchors; minIoU=${Limits.FACE_REINDEX_MATCH_MIN_IOU})"
                )
            }

            // 3. Delete only unmatched UNCONFIRMED old faces.
            val touched = HashSet<Long>()
            if (toDeleteUnconfirmed.isNotEmpty()) {
                for (f in toDeleteUnconfirmed) {
                    cacheSubtract(c, f)
                    touched.add(f.personId)
                }
                dao.deleteFaces(toDeleteUnconfirmed.map { it.id })
                existingAssignmentChanged = true
            }
            for (pid in touched) deleteIfEmptyUnnamed(pid)
        }

        // v1.0.18: Only bump reindexRevision when already-existing face assignments actually changed (never for brand-new photos).
        if (existingAssignmentChanged) {
            reindexRevision++
        }

        if (detected.isNotEmpty() || old.isNotEmpty()) {
            AppLogger.d(
                "FaceIndex",
                "FACES_SUMMARY: $uri -> ${detected.size} faces (auto=$autoAssign, join=$joined, new=$createdNew, " +
                    "kept=$confirmedKept, orphanReused=$orphanReused, orphaned=$confirmedOrphaned, reindexKept=$reindexKept, deferredMove=$deferredMove, " +
                    "unsorted=$unsorted, unalignedKept=$unalignedKept, rejectBlocked=$rejectBlocked, deletedUnconfirmed=${toDeleteUnconfirmed.size})"
            )
        }
        namesForPhoto(uri)
    }

    private suspend fun namesForPhoto(uri: String): String {
        val faces = dao.getFacesForPhoto(uri)
        return faces.mapNotNull { dao.getPerson(it.personId)?.name?.takeIf { n -> n.isNotBlank() } }.distinct().sorted().joinToString(",")
    }

    private suspend fun refreshPhotos(uris: Collection<String>) {
        for (u in uris.toSet()) dao.refreshPersonNames(u)
    }

    /** Marks a single face as user-confirmed (anchor for reclassify preview). */
    suspend fun confirmFace(faceId: Long) = mutex.withLock {
        val c = clusters()
        val f = dao.getFace(faceId) ?: return@withLock
        if (isUnsorted(f.personId)) return@withLock
        dao.setConfirmed(faceId)
        if (f.orphaned == 1) dao.clearFaceOrphaned(faceId) // v1.0.19: the user confirmed it by hand -> it is evidence again
        if (f.aligned == 1 && inCache.add(f.id)) c.add(f.personId, FaceClustering.fromBytes(f.embedding))
        recordAssignmentForFace(f, f.personId, source = "manual", path = "MANUAL_CONFIRM")
        AppLogger.i("FaceIndex", "FACE_CONFIRMED: face $faceId confirmed on person ${f.personId}")
    }

    /**
     * Names a person. If another person already has this name, the two are merged.
     * v1.0.16: does NOT auto-merge look-alike unnamed clusters in the background;
     * callers invoke [planMergePreview] to let the user confirm candidate faces.
     */
    suspend fun rename(personId: Long, rawName: String): Long = mutex.withLock {
        val c = clusters()
        if (isUnsorted(personId)) {
            AppLogger.w("FaceIndex", "PERSON_NAME_REFUSED: person $personId is the '자동 분류 안 됨' bucket; move its faces to a person instead")
            return@withLock personId
        }
        val name = rawName.trim().ifEmpty { null }
        val existing = if (name == null) null else dao.getAllPersons().firstOrNull { it.id != personId && it.unsorted == 0 && it.name.equals(name, ignoreCase = true) }
        val uris = dao.getPhotoUrisForPerson(personId)
        runInTransaction {
            if (existing != null) {
                val movedFaces = dao.getFacesForPerson(personId)
                val now = System.currentTimeMillis()
                dao.moveFaces(personId, existing.id)
                dao.moveRejects(personId, existing.id)
                dao.deletePerson(personId)
                c.merge(personId, existing.id)
                c.setNamed(existing.id, true)
                includeAll(c, existing.id)
                forgetOwnFaces(c, existing.id)
                for (mf in movedFaces) recordAssignmentForFace(mf, existing.id, source = "merge", path = "RENAME_MERGE", now = now)
                AppLogger.i("FaceIndex", "PERSON_MERGE: person $personId named '$name' merged into existing person ${existing.id} (${movedFaces.size} faces, ${uris.size} photos)")
                refreshPhotos(uris)
                existing.id
            } else {
                dao.setPersonName(personId, name)
                c.setNamed(personId, name != null)
                if (name != null) includeAll(c, personId)
                AppLogger.i("FaceIndex", "PERSON_NAME: person $personId -> '${name ?: ""}' (${uris.size} photos)")
                refreshPhotos(uris)
                personId
            }
        }
    }

    /** Merges [fromId] into [intoId]; into keeps its name (or takes from's name if it had none). */
    suspend fun merge(fromId: Long, intoId: Long) = mutex.withLock {
        mergeLocked(fromId, intoId, "PERSON_MERGE")
    }

    private suspend fun mergeLocked(fromId: Long, intoId: Long, tag: String) {
        if (fromId == intoId) return
        val c = clusters()
        val from = dao.getPerson(fromId)
        val into = dao.getPerson(intoId) ?: return
        if (from?.unsorted == 1 || into.unsorted == 1) {
            AppLogger.w("FaceIndex", "PERSON_MERGE_REFUSED: $fromId -> $intoId involves the '자동 분류 안 됨' bucket; move single faces instead")
            return
        }
        runInTransaction {
            val movedFaces = dao.getFacesForPerson(fromId)
            val uris = dao.getPhotoUrisForPerson(fromId)
            val now = System.currentTimeMillis()
            dao.moveFaces(fromId, intoId)
            dao.moveRejects(fromId, intoId)
            dao.deletePerson(fromId)
            c.merge(fromId, intoId)
            if (into.name == null && from?.name != null) dao.setPersonName(intoId, from.name)
            val named = (into.name ?: from?.name) != null
            c.setNamed(intoId, named)
            if (named) includeAll(c, intoId)
            forgetOwnFaces(c, intoId)
            for (mf in movedFaces) recordAssignmentForFace(mf, intoId, source = "merge", path = "MANUAL_MERGE", now = now)
            AppLogger.i("FaceIndex", "$tag: person $fromId '${from?.name ?: ""}' merged into $intoId '${into.name ?: from?.name ?: ""}' (${movedFaces.size} faces, ${uris.size} photos)")
            refreshPhotos(uris + dao.getPhotoUrisForPerson(intoId))
        }
    }

    // ---- v1.0.16: Merge preview after naming (replaces silent background auto-merge) ----

    data class MergeCandidate(
        val faceId: Long,
        val clusterId: Long,
        val photoUri: String,
        val sim: Float,
        val secondBestSim: Float?,
        val secondBestPersonId: Long?
    )

    data class MergePreviewPlan(
        val targetPersonId: Long,
        val targetName: String,
        val candidates: List<MergeCandidate>,
        val revision: Long = 0L,
        /** v1.0.27: set when merging one unnamed fragment into another person; confirmed faces keep their confirmed state. */
        val fragmentPersonId: Long? = null
    ) {
        val photoCount: Int get() = candidates.map { it.photoUri }.distinct().size
    }

    /**
     * Finds unconfirmed aligned faces in unnamed clusters whose individual cosine similarity to [personId]
     * is >= FACE_AUTO_ASSIGN_SIM (0.60) and not blocked by [personId]'s reject list. Nothing is changed here.
     */
    suspend fun planMergePreview(personId: Long): MergePreviewPlan? = mutex.withLock {
        val person = dao.getPerson(personId) ?: return@withLock null
        val name = person.name?.takeIf { it.isNotBlank() } ?: return@withLock null
        if (person.unsorted == 1) return@withLock null
        val t0 = System.currentTimeMillis()
        val allPersons = dao.getAllPersons()
        val unnamedIds = allPersons.filter { it.name == null && it.unsorted == 0 }.map { it.id }.toHashSet()
        val otherNamedIds = allPersons.filter { it.id != personId && it.name != null && it.unsorted == 0 }.map { it.id }.toHashSet()
        val allFacesRaw = dao.getAllFaces()
        logOrphansExcluded("merge preview person $personId", allFacesRaw)
        val allFaces = allFacesRaw.filter { isEvidence(it) }
        val targetFaces = allFaces.filter { it.personId == personId }
        if (targetFaces.isEmpty()) return@withLock MergePreviewPlan(personId, name, emptyList())
        val targetSum = sumOf(targetFaces.map { FaceClustering.fromBytes(it.embedding) })
        val otherNamedSums = allFaces.filter { it.personId in otherNamedIds }
            .groupBy { it.personId }
            .mapValues { (_, fs) -> sumOf(fs.map { FaceClustering.fromBytes(it.embedding) }) }
        val learned = FaceClustering.RejectModel.of(dao.getRejectsForPerson(personId).map { FaceClustering.fromBytes(it.embedding) })
        val candidates = ArrayList<MergeCandidate>()
        var blocked = 0
        val clusterIds = HashSet<Long>()
        for (f in allFaces) {
            if (f.personId !in unnamedIds || f.confirmed == 1) continue
            val e = FaceClustering.fromBytes(f.embedding)
            val sim = FaceClustering.cosine(e, targetSum)
            if (sim < FaceConfig.FACE_AUTO_ASSIGN_SIM) continue
            if (learned.blocks(e, sim)) { blocked++; continue }
            var secSim = -2f
            var secId: Long? = null
            for ((oid, osum) in otherNamedSums) {
                val os = FaceClustering.cosine(e, osum)
                if (os > secSim) { secSim = os; secId = oid }
            }
            clusterIds.add(f.personId)
            candidates.add(MergeCandidate(f.id, f.personId, f.photoUri, sim, if (secId != null) secSim else null, secId))
        }
        // v1.0.17: lowest similarity (most suspicious) first so borderline faces are visible at the top.
        candidates.sortBy { it.sim }
        AppLogger.i(
            "FaceIndex",
            "FACE_MERGE_PREVIEW: person $personId '$name': ${candidates.size} candidate faces across ${clusterIds.size} unnamed clusters " +
                "(blockedByReject=$blocked, threshold=${FaceConfig.FACE_AUTO_ASSIGN_SIM}, rev=$reindexRevision) in ${System.currentTimeMillis() - t0} ms"
        )
        MergePreviewPlan(personId, name, candidates, revision = reindexRevision)
    }

    /**
     * Applies only user-confirmed candidates from [plan]. Unchecked faces stay where they are (never learned as reject).
     * Merged faces keep confirmed=0 (only explicit 본인 맞음 / manual move sets confirmed=1).
     * Returns -1 if preview became stale because a reindex ran (logged FACE_PREVIEW_STALE).
     */
    suspend fun applyMergePreview(plan: MergePreviewPlan, confirmedFaceIds: Set<Long>): Int = withEditLock {
        if (plan.revision != reindexRevision) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: merge preview rejected (reindex ran: planRev=${plan.revision}, curRev=$reindexRevision)")
            return@withEditLock -1
        }
        if (dao.getPerson(plan.targetPersonId) == null) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: merge preview rejected (target person ${plan.targetPersonId} no longer exists)")
            return@withEditLock -1
        }
        if (plan.fragmentPersonId != null) {
            if (plan.candidates.none { it.faceId in confirmedFaceIds }) return@withEditLock 0
            if (backupBeforeFaceEdit("face_fragment_merge") == null) return@withEditLock -2
        }
        val c = clusters()
        val now = System.currentTimeMillis()
        val uris = HashSet<String>()
        val touchedClusters = HashSet<Long>()
        var merged = 0
        var staleSkipped = 0
        runInTransaction {
        for (cand in plan.candidates) {
            if (cand.faceId !in confirmedFaceIds) continue
            val f = dao.getFace(cand.faceId)
            if (f == null || f.personId != cand.clusterId || (f.confirmed == 1 && plan.fragmentPersonId == null)) {
                staleSkipped++
                continue
            }
            touchedClusters.add(f.personId)
            cacheSubtract(c, f)
            dao.setFacePerson(f.id, plan.targetPersonId)
            if (f.aligned == 1 && inCache.add(f.id)) c.add(plan.targetPersonId, FaceClustering.fromBytes(f.embedding))
            recordAssignmentForFace(
                f = f,
                personId = plan.targetPersonId,
                source = "merge",
                path = "MERGE_CONFIRMED",
                bestSim = cand.sim,
                secondBestSim = cand.secondBestSim,
                secondBestPersonId = cand.secondBestPersonId,
                now = now
            )
            uris.add(f.photoUri)
            merged++
        }
        if (staleSkipped > 0) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: merge preview skipped $staleSkipped stale faces for person ${plan.targetPersonId}")
        }
        for (cid in touchedClusters) deleteIfEmptyUnnamed(cid)
        refreshPhotos(uris)
        }
        AppLogger.i(
            "FaceIndex",
            "FACE_MERGE_CONFIRMED: person ${plan.targetPersonId} '${plan.targetName}': merged $merged of ${plan.candidates.size} " +
                "(${plan.candidates.size - merged} unchecked, staleSkipped=$staleSkipped) in ${uris.size} photos"
        )
        merged
    }

    /** v1.0.27: existing merge preview for one similar unnamed fragment -> [targetId]. Includes confirmed faces of the fragment. */
    suspend fun planFragmentMerge(fragmentId: Long, targetId: Long): MergePreviewPlan? = mutex.withLock {
        val target = dao.getPerson(targetId) ?: return@withLock null
        val frag = dao.getPerson(fragmentId) ?: return@withLock null
        if (fragmentId == targetId || target.unsorted == 1 || frag.unsorted == 1 || !frag.name.isNullOrBlank()) {
            AppLogger.w("FaceIndex", "FACE_FRAGMENT_MERGE_REFUSED: fragment $fragmentId -> target $targetId")
            return@withLock null
        }
        val anchors = anchorSets()
        val a = anchors.byPerson[targetId]?.takeIf { it.isNotEmpty() }
            ?: dao.getFacesForPerson(targetId).filter { isEvidence(it) }.map { FaceClustering.fromBytes(it.embedding) }
        val candidates = dao.getFacesForPerson(fragmentId).map { f ->
            val sim = FaceSplitMath.topKMean(FaceClustering.fromBytes(f.embedding), a)
            MergeCandidate(f.id, fragmentId, f.photoUri, if (sim.isNaN()) 0f else sim, null, null)
        }.sortedBy { it.sim }
        val name = target.name?.takeIf { it.isNotBlank() } ?: "이름 없음 $targetId"
        AppLogger.i("FaceIndex", "FACE_FRAGMENT_MERGE_PREVIEW: unnamed fragment $fragmentId -> $targetId: ${candidates.size} faces")
        MergePreviewPlan(targetId, name, candidates, revision = reindexRevision, fragmentPersonId = fragmentId)
    }

    /** One face (and the faces that look more like the target) to move. */
    data class MovePlan(val pickedFaceId: Long, val sourceId: Long, val targetId: Long, val moves: List<Move>) {
        val photoCount: Int get() = moves.map { it.photoUri }.distinct().size
    }
    data class Move(val faceId: Long, val photoUri: String, val simSource: Float, val simTarget: Float, val picked: Boolean)

    suspend fun planMove(faceId: Long, targetId: Long): MovePlan? = mutex.withLock {
        val picked = dao.getFace(faceId) ?: return@withLock null
        val sourceId = picked.personId
        if (sourceId == targetId) return@withLock null
        val target = dao.getPerson(targetId) ?: return@withLock null
        if (target.unsorted == 1) return@withLock null
        val fromBucket = isUnsorted(sourceId)
        val pickedE = FaceClustering.fromBytes(picked.embedding)
        val source = dao.getFacesForPerson(sourceId)
        val srcSum = FloatArray(pickedE.size)
        logOrphansExcluded("move plan face $faceId", source + dao.getFacesForPerson(targetId))
        source.filter { it.id != faceId && isEvidence(it) }.forEach { f -> FaceClustering.fromBytes(f.embedding).forEachIndexed { i, v -> srcSum[i] += v } }
        val tgtSum = if (picked.aligned == 1) pickedE.copyOf() else FloatArray(pickedE.size)
        dao.getFacesForPerson(targetId).filter { isEvidence(it) }.forEach { f -> FaceClustering.fromBytes(f.embedding).forEachIndexed { i, v -> tgtSum[i] += v } }
        val learned = FaceClustering.RejectModel.of(dao.getRejectsForPerson(targetId).map { FaceClustering.fromBytes(it.embedding) })
        val moves = ArrayList<Move>()
        moves.add(Move(faceId, picked.photoUri, FaceClustering.cosine(pickedE, srcSum), FaceClustering.cosine(pickedE, tgtSum), true))
        val targetCount = dao.countFacesForPerson(targetId)
        var confirmedKept = 0; var closerToSource = 0; var belowGate = 0; var learnedSkip = 0; var unaligned = 0
        for (f in if (fromBucket || picked.aligned == 0) emptyList() else source) {
            if (f.id == faceId) continue
            if (f.orphaned == 1) continue // v1.0.20: orphaned faces never move along
            if (f.confirmed == 1) { confirmedKept++; continue }
            if (f.aligned == 0) { unaligned++; continue }
            val e = FaceClustering.fromBytes(f.embedding)
            val s = FaceClustering.cosine(e, srcSum)
            val t = FaceClustering.cosine(e, tgtSum)
            if (t <= s) { closerToSource++; continue }
            if (t < FaceConfig.FACE_AUTO_ASSIGN_SIM) { belowGate++; continue }
            if (learned.blocks(e, t)) { learnedSkip++; continue }
            moves.add(Move(f.id, f.photoUri, s, t, false))
        }
        AppLogger.i("FaceIndex", "FACE_REASSIGN_PLAN: picked face $faceId, source $sourceId (${source.size}) -> target $targetId ($targetCount + picked); " +
            "moveAlong=${moves.size - 1}, closerToSource=$closerToSource, belowGate=$belowGate, rejectSkip=$learnedSkip, confirmed=$confirmedKept, unaligned=$unaligned")
        MovePlan(faceId, sourceId, targetId, moves)
    }

    /**
     * Applies a [planMove] result. The picked face becomes user-confirmed.
     * v1.0.16: ONLY the explicitly picked face (not move-along faces) is added to source's "아님" reject list
     * (FACE_MOVEALONG_NOT_REJECTED).
     * v1.0.24: learnExcluded=true (People screen: user tapped faces to exclude them) learns those faces as not target.
     * learnExcluded=false (legacy review: move-along faces left unchecked) keeps them on the source without learning.
     */
    suspend fun applyMove(plan: MovePlan, excluded: Set<Long> = emptySet(), learnExcluded: Boolean = false) = mutex.withLock {
        val c = clusters()
        val target = dao.getPerson(plan.targetId) ?: return@withLock
        val source = dao.getPerson(plan.sourceId)
        val learnSource = source != null && source.unsorted == 0
        val now = System.currentTimeMillis()
        var learned = 0; var forgotten = 0; var moveAlongNotRejected = 0; var excludedKept = 0; var excludedLearned = 0
        val moving = plan.moves.filter { it.picked || it.faceId !in excluded }
        runInTransaction {
        for (m in plan.moves) if (!m.picked && m.faceId in excluded) {
            val f = dao.getFace(m.faceId) ?: continue
            if (f.personId != plan.sourceId) continue
            // v1.0.18: Do NOT call dao.setConfirmed(f.id)! Excluding from target only means "not target", NOT "confirmed as source".
            // v1.0.24: only faces the user explicitly excluded are learned as '아님' for the target.
            // An unchecked move-along face just stays on the source person.
            if (learnExcluded && learnReject(c, plan.targetId, f, now)) { learned++; excludedLearned++ }
            recordAssignmentForFace(f, plan.sourceId, source = "manual", path = "MOVE_EXCLUDED_KEPT", bestSim = m.simSource, secondBestSim = m.simTarget, secondBestPersonId = plan.targetId, now = now)
            excludedKept++
        }
        for (m in moving) {
            val f = dao.getFace(m.faceId) ?: continue
            if (f.personId != plan.sourceId) continue
            val wasCounted = inCache.contains(f.id)
            cacheSubtract(c, f)
            dao.setFacePerson(f.id, plan.targetId)
            if (m.picked) dao.setConfirmed(f.id)
            // v1.0.21: the user moved this face by hand, so a preserved (orphaned) face becomes evidence again.
            if (m.picked && f.orphaned == 1) {
                dao.clearFaceOrphaned(f.id)
                AppLogger.i("FaceIndex", "FACE_ORPHAN_CLEARED_BY_MOVE: orphaned face ${f.id} moved by the user ${plan.sourceId} -> ${plan.targetId}; orphaned=0")
            }
            if (f.aligned == 1 && (wasCounted || target.name != null || m.picked)) { inCache.add(f.id); c.add(plan.targetId, FaceClustering.fromBytes(f.embedding)) }
            if (m.picked) {
                if (learnSource && learnReject(c, plan.sourceId, f, now)) learned++
            } else {
                moveAlongNotRejected++
            }
            forgotten += forgetReject(plan.targetId, f)
            recordAssignmentForFace(
                f = f,
                personId = plan.targetId,
                source = if (m.picked) "manual" else "move-along",
                path = if (m.picked) "MOVE_PICKED" else "MOVE_ALONG",
                bestSim = m.simTarget,
                secondBestSim = m.simSource,
                secondBestPersonId = plan.sourceId,
                now = now
            )
        }
        if (forgotten > 0) reloadRejects(c, plan.targetId)
        if (moveAlongNotRejected > 0) {
            AppLogger.i(
                "FaceIndex",
                "FACE_MOVEALONG_NOT_REJECTED: $moveAlongNotRejected move-along faces (person ${plan.sourceId} -> ${plan.targetId}) not added to reject list; only explicitly picked face learned"
            )
        }
        AppLogger.i("FaceIndex", "FACE_REASSIGN_SUMMARY: ${moving.size} faces in ${moving.map { it.photoUri }.distinct().size} photos (${plan.moves.size - moving.size} excluded) moved ${plan.sourceId} -> ${plan.targetId}")
        if (excludedKept > 0) {
            if (learnExcluded) {
                AppLogger.i("FaceIndex", "FACE_MOVE_EXCLUDED_LEARNED: $excludedKept faces explicitly excluded by the user stayed on person ${plan.sourceId}; +$excludedLearned learned as '아님' for person ${plan.targetId}")
            } else {
                AppLogger.i("FaceIndex", "FACE_MOVE_UNCHECKED_NOT_LEARNED: $excludedKept unchecked move-along faces stayed on person ${plan.sourceId} and were NOT learned as '아님' for person ${plan.targetId}")
            }
        }
        val pickedLearned = learned - excludedLearned
        AppLogger.i("FaceIndex", "FACE_MOVE_LEARNED_SUMMARY: learned '아님' +$learned (picked face on source ${plan.sourceId}: +$pickedLearned; explicitly excluded faces on target ${plan.targetId}: +$excludedLearned; learnExcluded=$learnExcluded), forgot -$forgotten on target ${plan.targetId}; ${learnedNote(c, plan.sourceId)}; ${learnedNote(c, plan.targetId)}")
        deleteIfEmptyUnnamed(plan.sourceId)
        refreshPhotos(moving.map { it.photoUri })
        }
        if (excludedKept > 0) {
            val excludedNote = if (learnExcluded) "explicitly excluded by the user; +$excludedLearned learned as '아님' for person ${plan.targetId}" else "left unchecked; not learned as '아님' for person ${plan.targetId}"
            AppLogger.i("FaceIndex", "FACE_MOVE_EXCLUDED_NOT_CONFIRMED: $excludedKept excluded faces kept on person ${plan.sourceId} without confirming ($excludedNote)")
        }
    }

    data class RemovePlan(val personId: Long, val pickedFaceId: Long?, val removes: List<Removal>, val learnedBefore: Int) {
        val photoCount: Int get() = removes.map { it.photoUri }.distinct().size
        val isCleanup: Boolean get() = pickedFaceId == null
    }
    data class Removal(val faceId: Long, val photoUri: String, val simPerson: Float, val simRemoved: Float, val picked: Boolean)

    private fun sumOf(vs: List<FloatArray>, dim: Int = 128): FloatArray {
        val s = FloatArray(vs.firstOrNull()?.size ?: dim)
        vs.forEach { v -> for (i in s.indices) s[i] += v[i] }
        return s
    }

    private fun minus(sum: FloatArray, e: FloatArray) = FloatArray(sum.size) { sum[it] - e[it] }

    suspend fun planRemove(faceId: Long): RemovePlan? = mutex.withLock {
        val picked = dao.getFace(faceId) ?: return@withLock null
        val person = dao.getPerson(picked.personId) ?: return@withLock null
        if (person.unsorted == 1) return@withLock null
        val faces = dao.getFacesForPerson(person.id)
        val earlier = dao.getRejectsForPerson(person.id).map { FaceClustering.fromBytes(it.embedding) }
        val pickedE = FaceClustering.fromBytes(picked.embedding)
        logOrphansExcluded("remove plan face $faceId", faces)
        val rest = sumOf(faces.filter { it.id != faceId && isEvidence(it) }.map { FaceClustering.fromBytes(it.embedding) })
        val removes = arrayListOf(Removal(faceId, picked.photoUri, FaceClustering.cosine(pickedE, rest), Float.NaN, true))
        var closer = 0; var belowGate = 0; var confirmed = 0; var unaligned = 0
        if (picked.aligned == 1) {
            val learned = FaceClustering.RejectModel.of(earlier + listOf(pickedE))
            for (g in faces) {
                if (g.id == faceId) continue
                if (g.orphaned == 1) continue // v1.0.20: orphaned faces are never proposed for removal
                if (g.confirmed == 1) { confirmed++; continue }
                if (g.aligned == 0) { unaligned++; continue }
                val e = FaceClustering.fromBytes(g.embedding)
                val s = FaceClustering.cosine(e, minus(rest, e))
                val r = learned.sim(e)
                if (r <= s) { closer++; continue }
                if (r < FaceConfig.FACE_AUTO_ASSIGN_SIM) { belowGate++; continue }
                removes.add(Removal(g.id, g.photoUri, s, r, false))
            }
        }
        AppLogger.i("FaceIndex", "FACE_REMOVE_PLAN: picked face $faceId of person ${person.id} (${faces.size} faces); proposed=${removes.size - 1}, closer=$closer, belowGate=$belowGate, confirmed=$confirmed, unaligned=$unaligned")
        RemovePlan(person.id, faceId, removes, earlier.size)
    }

    suspend fun planCleanup(personId: Long): RemovePlan? = mutex.withLock {
        val person = dao.getPerson(personId) ?: return@withLock null
        if (person.unsorted == 1) return@withLock null
        val t0 = System.currentTimeMillis()
        val facesRaw = dao.getFacesForPerson(personId)
        logOrphansExcluded("cleanup preview person $personId", facesRaw)
        val faces = facesRaw.filter { isEvidence(it) }
        val es = faces.map { FaceClustering.fromBytes(it.embedding) }
        val center = FaceClustering.robustCenter(es, FaceConfig.FACE_AUTO_ASSIGN_SIM)
        if (es.size > FaceConfig.FACE_CLEANUP_SAMPLE) AppLogger.i("FaceIndex", "FACE_CLEANUP_SAMPLED: person $personId has ${es.size} faces; start searched among ${FaceConfig.FACE_CLEANUP_SAMPLE}")
        val earlier = dao.getRejectsForPerson(personId).map { FaceClustering.fromBytes(it.embedding) }
        val learned = FaceClustering.RejectModel.of(earlier)
        val removes = ArrayList<Removal>()
        var low = 0; var likeRemoved = 0
        for ((i, f) in faces.withIndex()) {
            if (f.confirmed == 1) continue
            val e = es[i]
            val inCore = FaceClustering.cosine(e, center.sum) >= FaceConfig.FACE_AUTO_ASSIGN_SIM && center.members > 1
            val s = FaceClustering.cosine(e, if (inCore) minus(center.sum, e) else center.sum)
            val r = learned.sim(e)
            when {
                s < FaceConfig.FACE_AUTO_ASSIGN_SIM -> { low++; removes.add(Removal(f.id, f.photoUri, s, r, false)) }
                !r.isNaN() && r >= s -> { likeRemoved++; removes.add(Removal(f.id, f.photoUri, s, r, false)) }
            }
        }
        removes.sortBy { it.simPerson }
        AppLogger.i("FaceIndex", "FACE_CLEANUP_PLAN: person $personId (${faces.size} aligned); proposed=${removes.size} (low=$low, likeRemoved=$likeRemoved) in ${System.currentTimeMillis() - t0} ms")
        RemovePlan(personId, null, removes, earlier.size)
    }

    /**
     * v1.0.26: [checkedLookalikes] != null means the preview started UNCHECKED: only the picked face and the
     * look-alikes the user checked are removed, only those are learned as '아님', and unchecked look-alikes stay
     * without being confirmed. A DB backup is made before applying.
     */
    suspend fun applyRemove(plan: RemovePlan, kept: Set<Long> = emptySet(), checkedLookalikes: Set<Long>? = null): Boolean = withEditLock {
        val c = clusters()
        val person = dao.getPerson(plan.personId) ?: return@withEditLock false
        if (person.unsorted == 1) return@withEditLock false
        if (backupBeforeFaceEdit("face_remove") == null) return@withEditLock false
        val now = System.currentTimeMillis()
        runInTransaction {
        if (checkedLookalikes == null) for (r in plan.removes) if (!r.picked && r.faceId in kept) {
            val f = dao.getFace(r.faceId) ?: continue
            if (f.personId != plan.personId) continue
            dao.setConfirmed(f.id)
            if (f.aligned == 1 && inCache.add(f.id)) c.add(f.personId, FaceClustering.fromBytes(f.embedding))
            recordAssignmentForFace(f, plan.personId, source = "manual", path = "REMOVE_KEPT_CONFIRMED", bestSim = r.simPerson, now = now)
        }
        val going = plan.removes.filter { it.picked || (if (checkedLookalikes != null) it.faceId in checkedLookalikes else it.faceId !in kept) }
            .mapNotNull { r -> dao.getFace(r.faceId)?.takeIf { it.personId == plan.personId }?.let { r to it } }
        var learned = 0
        for ((_, f) in going) if (learnReject(c, plan.personId, f, now)) learned++
        val counted = going.associate { (_, f) -> f.id to inCache.contains(f.id) }
        for ((_, f) in going) cacheSubtract(c, f)
        val uris = HashSet<String>()
        if (!plan.isCleanup) {
            val newId = dao.insertPerson(PersonEntity(createdAt = now))
            for ((r, f) in going) {
                dao.setFacePerson(f.id, newId)
                if (r.picked) dao.setConfirmed(f.id)
                if (f.aligned == 1 && (r.picked || counted[f.id] == true)) { inCache.add(f.id); c.add(newId, FaceClustering.fromBytes(f.embedding)) }
                recordAssignmentForFace(f, newId, source = "manual", path = if (r.picked) "REMOVE_PICKED" else "REMOVE_LOOKALIKE", bestSim = r.simPerson, now = now)
                uris.add(f.photoUri)
            }
        } else {
            var newClusters = 0
            for ((r, f) in going) {
                val e = FaceClustering.fromBytes(f.embedding)
                val d = c.decide(e)
                val to = d.clusterId ?: dao.insertPerson(PersonEntity(createdAt = now)).also { newClusters++ }
                dao.setFacePerson(f.id, to)
                c.add(to, e); inCache.add(f.id)
                recordAssignmentForFace(f, to, source = "auto", path = "CLEANUP_MOVED", bestSim = d.bestSim, secondBestSim = d.secondBestSim, secondBestPersonId = d.secondBestClusterId, now = now)
                uris.add(f.photoUri)
            }
            if (going.isNotEmpty()) AppLogger.i("FaceIndex", "FACE_CLEANUP_SUMMARY: ${going.size} faces out of person ${plan.personId} ($newClusters new clusters), ${plan.removes.size - going.size} kept")
        }
        AppLogger.i("FaceIndex", "FACE_REJECT_LEARNED: +$learned from ${if (plan.isCleanup) "정리" else "빼기"}; ${learnedNote(c, plan.personId)} (${going.size} faces in ${uris.size} photos)")
        if (checkedLookalikes != null) AppLogger.i("FaceIndex", "FACE_REMOVE_CHECKED_ONLY: person ${plan.personId}: picked + ${checkedLookalikes.size} checked look-alikes removed and learned; ${plan.removes.count { !it.picked && it.faceId !in checkedLookalikes }} unchecked look-alikes stayed without learning or confirmation")
        deleteIfEmptyUnnamed(plan.personId)
        refreshPhotos(uris)
        }
        true
    }

    suspend fun removeFace(faceId: Long) {
        val plan = planRemove(faceId) ?: return
        applyRemove(plan.copy(removes = plan.removes.filter { it.picked }))
    }

    suspend fun forgetLearned(personId: Long) = mutex.withLock {
        val c = clusters()
        val n = dao.deleteRejectsForPerson(personId)
        c.setRejects(personId, emptyList())
        AppLogger.i("FaceIndex", "FACE_REJECT_CLEARED: person $personId: $n learned faces forgotten by the user")
        n
    }

    suspend fun rejectsForPerson(personId: Long): List<FaceRejectEntity> = mutex.withLock {
        dao.getRejectsForPerson(personId)
    }

    suspend fun deleteReject(personId: Long, rejectId: Long): Boolean = mutex.withLock {
        val c = clusters()
        val n = dao.deleteRejectById(rejectId)
        if (n > 0) {
            reloadRejects(c, personId)
            AppLogger.i("FaceIndex", "FACE_REJECT_DELETED: person $personId: reject $rejectId removed by user")
        }
        n > 0
    }

    // ---- v1.0.16: Reclassify preview using ONLY user-confirmed faces as references ----

    data class ReclassifyChange(
        val faceId: Long,
        val photoUri: String,
        val fromPersonId: Long,
        val fromName: String?,
        val toPersonId: Long?,
        val toName: String?,
        val sim: Float,
        val secondBestSim: Float?,
        val secondBestPersonId: Long?,
        val isDeferredMove: Boolean = false
    )

    data class ReclassifyPlan(
        val changes: List<ReclassifyChange>,
        val confirmedAnchorsCount: Int,
        val peopleWithAnchors: Int,
        val skippedNoAnchor: Int,
        val keptUnchanged: Int,
        val anchorsPerPerson: Map<Long, Pair<String, Int>> = emptyMap(),
        val revision: Long = 0L,
        val deferredMovesTotal: Int = 0,
        val deferredMovesNoAnchor: Int = 0,
        val deferredNoAnchorNames: List<String> = emptyList(),
        /** v1.0.20: confirmed faces from older versions (legacy_confirmed) not used as anchors until re-confirmed. */
        val legacyAnchorsExcluded: Int = 0,
        /** v1.0.27: moves not proposed because the destination remembers the face as '아님'. */
        val vetoedByReject: Int = 0
    )

    /**
     * Recomputes assignments using ONLY user-confirmed (confirmed=1, aligned=1) faces of named people as references.
     * Named people without any confirmed face are left untouched. Nothing is changed here.
     */
    suspend fun planReclassify(): ReclassifyPlan = mutex.withLock {
        val t0 = System.currentTimeMillis()
        val persons = dao.getAllPersons()
        val personMap = persons.associateBy { it.id }
        val allFaces = dao.getAllFaces()
        val rejects = dao.getAllRejects().groupBy { it.personId }
        val ref = FaceClustering()
        val moveExcludedConfirmed = dao.getMoveExcludedConfirmedFaceIds().toHashSet()
        val legacyConfirmed = dao.getLegacyConfirmedFaceIds().toHashSet()
        var legacyExcludedTotal = 0
        val anchoredNamedIds = HashSet<Long>()
        val anchorsPerPerson = LinkedHashMap<Long, Pair<String, Int>>()
        var anchorsCount = 0
        var skippedNoAnchor = 0
        var rejectPersonsIgnored = 0
        var vetoedByReject = 0
        val rejectModels = HashMap<Long, FaceClustering.RejectModel>()
        var skippedNoAnchorUnnamed = 0
        for (p in persons) {
            // v1.0.25: unnamed persons (e.g. a split-off "이름 없음 N") with confirmed anchors are references too.
            if (p.unsorted == 1) continue
            val confirmedAll = allFaces.filter { it.personId == p.id && it.confirmed == 1 && it.aligned == 1 }
            // v1.0.19: orphaned confirmed faces (not re-detected) and faces confirmed only because they were
            // excluded from a move in v1.0.16/17 (provenance MOVE_EXCLUDED_CONFIRMED, never confirmed by hand later)
            // are NOT anchors.
            val orphanAnchors = confirmedAll.filter { it.orphaned == 1 }
            val excludedAnchors = confirmedAll.filter { it.orphaned == 0 && it.id in moveExcludedConfirmed }
            // v1.0.20: legacy_confirmed faces (older versions) are not anchors until the user re-confirms them.
            val legacyAnchors = confirmedAll.filter { it.orphaned == 0 && it.id !in moveExcludedConfirmed && it.id in legacyConfirmed }
            legacyExcludedTotal += legacyAnchors.size
            val confirmed = confirmedAll.filter { it.orphaned == 0 && it.id !in moveExcludedConfirmed && it.id !in legacyConfirmed }
            if (legacyAnchors.isNotEmpty()) {
                AppLogger.i("FaceIndex", "FACE_LEGACY_ANCHOR_EXCLUDED: person ${p.id} '${p.name}': ${legacyAnchors.size} legacy_confirmed faces ${legacyAnchors.map { it.id }} not used as anchors until the user re-confirms them (anchors left=${confirmed.size})")
            }
            if (orphanAnchors.isNotEmpty() || excludedAnchors.isNotEmpty()) {
                AppLogger.i(
                    "FaceIndex",
                    "FACE_ANCHOR_EXCLUDED: person ${p.id} '${p.name}': ${orphanAnchors.size} orphaned confirmed faces ${orphanAnchors.map { it.id }} and " +
                        "${excludedAnchors.size} move-excluded confirmed faces ${excludedAnchors.map { it.id }} not used as anchors (anchors left=${confirmed.size})"
                )
            }
            if (confirmed.isEmpty()) {
                if (p.name.isNullOrBlank()) skippedNoAnchorUnnamed++ else skippedNoAnchor++
                continue
            }
            anchoredNamedIds.add(p.id)
            anchorsPerPerson[p.id] = (p.name?.takeIf { it.isNotBlank() } ?: "이름 없음 ${p.id}") to confirmed.size
            anchorsCount += confirmed.size
            ref.put(p.id, true, confirmed.map { FaceClustering.fromBytes(it.embedding) })
            // v1.0.26: reclassify decides from confirmed anchors only; '아님' memory is not used to decide (it may be polluted), like the general cleanup.
            // A destination's '아님' memory can only VETO a move TO that destination (explicit user exclusion), never cause an unassign.
            if (!rejects[p.id].isNullOrEmpty()) rejectPersonsIgnored++
            rejects[p.id]?.let { rs -> rejectModels[p.id] = FaceClustering.RejectModel.of(rs.map { FaceClustering.fromBytes(it.embedding) }) }
        }
        // v1.0.25: same anchor rule as the split cleanup (anchorSets); logged if the two ever disagree.
        val sharedAnchors = anchorSets()
        val sharedCount = sharedAnchors.byPerson.values.sumOf { it.size }
        if (sharedCount != anchorsCount) AppLogger.w("FaceIndex", "FACE_ANCHOR_RULE_MISMATCH: reclassify anchors=$anchorsCount, shared anchorSets=$sharedCount")
        else AppLogger.i("FaceIndex", "FACE_ANCHOR_RULE_SHARED: reclassify uses the same anchor rule as split cleanup (anchors=$anchorsCount, unnamed anchored persons=${anchoredNamedIds.count { personMap[it]?.name.isNullOrBlank() }})")
        val deferredIds = dao.getDeferredMoveFaceIds().toHashSet()
        val changes = ArrayList<ReclassifyChange>()
        var kept = 0
        var moves = 0
        var unassigns = 0
        var deferredTotal = 0
        var deferredNoAnchor = 0
        val deferredNoAnchorNames = LinkedHashSet<String>()
        for (f in allFaces) {
            if (f.confirmed == 1 || f.aligned == 0) continue
            val cur = personMap[f.personId] ?: continue
            if (cur.unsorted == 1) continue
            val isDeferred = f.id in deferredIds
            if (isDeferred) deferredTotal++
            val unanchoredNamed = !cur.name.isNullOrBlank() && cur.id !in anchoredNamedIds
            if (anchoredNamedIds.isEmpty()) {
                if (isDeferred && unanchoredNamed) {
                    deferredNoAnchor++
                    cur.name?.let { deferredNoAnchorNames.add(it) }
                } else if (isDeferred) {
                    deferredNoAnchor++
                }
                kept++
                continue
            }
            if (unanchoredNamed && !isDeferred) {
                kept++
                continue
            }
            val e = FaceClustering.fromBytes(f.embedding)
            val d = ref.decide(e)
            val secSim = d.secondBestSim.takeIf { !it.isNaN() }
            when {
                (d.kind == FaceClustering.Kind.AUTO_ASSIGN || (d.kind == FaceClustering.Kind.JOIN && d.clusterId != null && d.clusterId in anchoredNamedIds)) && d.clusterId != null && d.clusterId != f.personId -> {
                    val toP = personMap[d.clusterId]
                    val rj = rejectModels[d.clusterId]?.sim(e) ?: Float.NaN
                    if (!rj.isNaN() && rj >= d.bestSim) {
                        vetoedByReject++
                        kept++
                    } else {
                        changes.add(ReclassifyChange(f.id, f.photoUri, f.personId, cur.name, d.clusterId, toP?.name, d.bestSim, secSim, d.secondBestClusterId, isDeferredMove = isDeferred))
                        moves++
                    }
                }
                !unanchoredNamed && d.kind == FaceClustering.Kind.NEW && f.personId in anchoredNamedIds -> {
                    changes.add(ReclassifyChange(f.id, f.photoUri, f.personId, cur.name, null, null, if (d.bestSim.isNaN()) 0f else d.bestSim, secSim, d.secondBestClusterId, isDeferredMove = isDeferred))
                    unassigns++
                }
                else -> {
                    if (isDeferred && unanchoredNamed) {
                        deferredNoAnchor++
                        cur.name?.let { deferredNoAnchorNames.add(it) }
                    }
                    kept++
                }
            }
        }
        changes.sortBy { it.sim }
        AppLogger.i("FaceIndex", "FACE_RECLASSIFY_REJECTS_IGNORED: '아님' memory of $rejectPersonsIgnored persons not used to decide reclassify proposals (confirmed anchors only); $vetoedByReject moves vetoed because the destination remembers the face as '아님'; unnamed persons without anchors not counted as people without anchors ($skippedNoAnchorUnnamed)")
        AppLogger.i(
            "FaceIndex",
            "FACE_RECLASSIFY_PREVIEW: anchors=$anchorsCount (${anchoredNamedIds.size} people, skippedNoAnchor=$skippedNoAnchor), " +
                "proposed=${changes.size} (move=$moves, unassign=$unassigns), deferredTotal=$deferredTotal, deferredNoAnchor=$deferredNoAnchor, legacyExcluded=$legacyExcludedTotal, kept=$kept in ${System.currentTimeMillis() - t0} ms"
        )
        ReclassifyPlan(
            changes = changes,
            confirmedAnchorsCount = anchorsCount,
            peopleWithAnchors = anchoredNamedIds.size,
            skippedNoAnchor = skippedNoAnchor,
            keptUnchanged = kept,
            anchorsPerPerson = anchorsPerPerson,
            revision = reindexRevision,
            deferredMovesTotal = deferredTotal,
            deferredMovesNoAnchor = deferredNoAnchor,
            deferredNoAnchorNames = deferredNoAnchorNames.toList(),
            legacyAnchorsExcluded = legacyExcludedTotal,
            vetoedByReject = vetoedByReject
        )
    }

    /**
     * Backs up the DB (FACE_DB_BACKUP) and applies only user-accepted changes from [plan].
     * Returns -1 if preview is stale (reindex ran, logged FACE_PREVIEW_STALE),
     * or -2 if DB backup failed (aborted, logged FACE_DB_BACKUP_ABORT).
     */
    suspend fun applyReclassify(plan: ReclassifyPlan, acceptedFaceIds: Set<Long>): Int = withEditLock {
        if (plan.revision != reindexRevision) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: reclassify preview rejected (reindex ran: planRev=${plan.revision}, curRev=$reindexRevision)")
            return@withEditLock -1
        }
        val toApply = plan.changes.filter { it.faceId in acceptedFaceIds }
        if (toApply.isEmpty()) return@withEditLock 0
        if (!DbBackup.preEditBackup(context, db, "reclassify")) return@withEditLock -2
        val now = System.currentTimeMillis()
        val uris = HashSet<String>()
        val touched = HashSet<Long>()
        val unassignedClustering = FaceClustering()
        var applied = 0
        var staleSkipped = 0
        runInTransaction {
        for (ch in toApply) {
            val f = dao.getFace(ch.faceId)
            if (f == null || f.personId != ch.fromPersonId || f.confirmed == 1) {
                staleSkipped++
                continue
            }
            if (ch.toPersonId != null && dao.getPerson(ch.toPersonId) == null) {
                staleSkipped++
                continue
            }
            touched.add(f.personId)
            val destPersonId: Long
            val path: String
            if (ch.toPersonId != null) {
                destPersonId = ch.toPersonId
                path = "RECLASSIFY_MOVE"
            } else {
                val e = FaceClustering.fromBytes(f.embedding)
                val d = unassignedClustering.decide(e)
                destPersonId = d.clusterId ?: dao.insertPerson(PersonEntity(createdAt = now))
                unassignedClustering.add(destPersonId, e)
                path = "RECLASSIFY_UNASSIGN"
            }
            dao.setFacePerson(f.id, destPersonId)
            recordAssignmentForFace(
                f = f,
                personId = destPersonId,
                source = "reclassify",
                path = path,
                bestSim = ch.sim,
                secondBestSim = ch.secondBestSim,
                secondBestPersonId = ch.secondBestPersonId,
                now = now
            )
            uris.add(f.photoUri)
            applied++
        }
        if (staleSkipped > 0) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: reclassify skipped $staleSkipped stale faces")
        }
        for (pid in touched) deleteIfEmptyUnnamed(pid)
        refreshPhotos(uris)
        }
        clustering = null
        AppLogger.i(
            "FaceIndex",
            "FACE_RECLASSIFY_APPLIED: applied=$applied of ${plan.changes.size} (${plan.changes.size - applied} unchecked, staleSkipped=$staleSkipped) in ${uris.size} photos"
        )
        applied
    }

    data class LegacyConfirmedFace(val faceId: Long, val personId: Long, val personName: String?, val photoUri: String, val orphaned: Boolean)

    /** v1.0.20: confirmed faces carried over from older versions (latest provenance legacy_confirmed) for the re-check screen. */
    suspend fun legacyConfirmedFaces(): List<LegacyConfirmedFace> = mutex.withLock {
        val ids = dao.getLegacyConfirmedFaceIds().toHashSet()
        val persons = dao.getAllPersons().associateBy { it.id }
        val list = dao.getAllFaces().filter { it.id in ids && it.confirmed == 1 }
            .map { LegacyConfirmedFace(it.id, it.personId, persons[it.personId]?.name, it.photoUri, it.orphaned == 1) }
            .sortedWith(compareBy({ it.personName ?: "" }, { it.personId }, { it.faceId }))
        AppLogger.i("FaceIndex", "FACE_LEGACY_REVIEW_LIST: ${list.size} legacy_confirmed faces shown for re-check")
        list
    }

    /**
     * v1.0.20: anchor count per named person, using the same anchor rules as planReclassify
     * (confirmed, aligned, not orphaned, not move-excluded, not legacy_confirmed).
     */
    suspend fun anchorCountsByPerson(): Map<Long, Int> = mutex.withLock {
        val moveExcluded = dao.getMoveExcludedConfirmedFaceIds().toHashSet()
        val legacy = dao.getLegacyConfirmedFaceIds().toHashSet()
        val persons = dao.getAllPersons().filter { it.unsorted == 0 && !it.name.isNullOrBlank() }
        val faces = dao.getAllFaces()
        val out = LinkedHashMap<Long, Int>()
        for (p in persons) {
            out[p.id] = faces.count { it.personId == p.id && it.confirmed == 1 && it.aligned == 1 && it.orphaned == 0 && it.id !in moveExcluded && it.id !in legacy }
        }
        val zero = out.filterValues { it == 0 }.keys
        if (zero.isNotEmpty()) AppLogger.i("FaceIndex", "FACE_PERSON_NO_ANCHOR: ${zero.size} named people have 0 anchor faces: $zero")
        out
    }

    fun observePeople() = dao.observePeople()
    fun observePerson(id: Long) = dao.observePerson(id)
    fun observeFaces(personId: Long) = dao.observeFacesForPerson(personId)
    suspend fun face(id: Long) = dao.getFace(id)
    suspend fun personName(id: Long) = dao.getPerson(id)?.name
    fun observeRejectCount(personId: Long) = dao.observeRejectCount(personId)

    /** v1.0.14: photos deleted by the user (trash confirmed): drop their faces from the clustering cache and DB. */
    suspend fun forgetPhotos(uris: Collection<String>) = mutex.withLock {
        val c = clusters()
        val touched = HashSet<Long>()
        var n = 0
        runInTransaction {
            for (u in uris) {
                val fs = dao.getFacesForPhoto(u)
                for (f in fs) { cacheSubtract(c, f); touched.add(f.personId) }
                if (fs.isNotEmpty()) {
                    dao.deleteAssignmentsForPhoto(u)
                    dao.deleteFacesForPhoto(u)
                    n += fs.size
                }
            }
            for (pid in touched) deleteIfEmptyUnnamed(pid)
        }
        if (n > 0) AppLogger.i("FaceIndex", "FACES_PHOTO_DELETED: $n faces of ${uris.size} deleted photos removed")
    }

    // ======================= v1.0.25: face split (multi-select -> new unnamed person) and anchor-based cleanup =======================

    data class SplitCandidate(
        val faceId: Long,
        val photoUri: String,
        val simSource: Float,
        val simTarget: Float,
        val simOther: Float,
        val otherPersonId: Long?,
        val destPersonId: Long?,
        val year: Int?,
        val reason: String
    ) {
        val margin: Float get() = if (simSource.isNaN()) simTarget else simTarget - simSource
    }

    data class SplitPlan(
        val sourceId: Long,
        val targetId: Long?,
        val proposed: List<SplitCandidate>,
        /** Proposed, but the source score is below FACE_AUTO_ASSIGN_SIM: "기준에도 없는 모습". Shown separately, unchecked. */
        val notInAnchors: List<SplitCandidate>,
        val ambiguous: List<SplitCandidate>,
        val sourceAnchorCount: Int,
        val targetAnchorCount: Int,
        val anchorYears: Map<Int, Int>,
        val unknownYearAnchors: Int,
        val missingYears: List<Int>,
        val needsSourceAnchors: Boolean,
        val needsTargetAnchors: Boolean,
        val revision: Long,
        /** v1.0.26: other unnamed persons whose confirmed anchors are similar (>= FACE_CLUSTER_SIM) to the target's anchors. */
        val similarUnnamed: List<Long> = emptyList()
    ) {
        val isGeneral: Boolean get() = targetId == null
    }

    data class SplitCreateResult(val newPersonId: Long, val moved: Int, val learned: Int, val backupBytes: Long)

    private class AnchorSets(val byPerson: Map<Long, List<FloatArray>>, val anchorIds: Set<Long>)

    /** v1.0.25: ONE anchor rule shared by the split cleanup, the general cleanup and planReclassify. */
    private suspend fun anchorSets(): AnchorSets {
        val moveExcluded = dao.getMoveExcludedConfirmedFaceIds().toHashSet()
        val legacy = dao.getLegacyConfirmedFaceIds().toHashSet()
        val persons = dao.getAllPersons().filter { it.unsorted == 0 }.associateBy { it.id }
        val anchors = HashMap<Long, MutableList<FloatArray>>()
        val ids = HashSet<Long>()
        for (f in dao.getAllFaces()) {
            if (f.personId !in persons) continue
            if (f.confirmed != 1 || f.aligned != 1 || f.orphaned != 0) continue
            if (f.id in moveExcluded || f.id in legacy) continue
            anchors.getOrPut(f.personId) { ArrayList() }.add(FaceClustering.fromBytes(f.embedding))
            ids.add(f.id)
        }
        return AnchorSets(anchors, ids)
    }

    private suspend fun yearOf(uri: String, cache: HashMap<String, Int?>): Int? {
        if (cache.containsKey(uri)) return cache[uri]
        val p = db.photoDao().getPhotoByUri(uri)
        val t = p?.dateTaken ?: p?.dateModified
        val y = if (t == null || t <= 0L) null else java.util.Calendar.getInstance().apply { timeInMillis = t }.get(java.util.Calendar.YEAR)
        cache[uri] = y
        return y
    }

    /**
     * v1.0.28: runs an edit under the face lock. If storage is insufficient for the backup, the attempt stops before
     * writing, the lock is released while the user decides, and the whole edit is rerun (re-checking its preconditions).
     */
    private suspend fun <T> withEditLock(block: suspend () -> T): T {
        var decision: DbBackup.Decision? = null
        while (true) {
            try {
                val d = decision
                return if (d == null) mutex.withLock { block() }
                else kotlinx.coroutines.withContext(d) { mutex.withLock { block() } }
            } catch (e: DbBackup.ConsentRequired) {
                AppLogger.i("FaceIndex", "FACE_LOCK_RELEASED: low-space dialog for ${e.reason}; face processing lock released until the user chooses")
                val c = DbBackup.askConsent(e.reason, e.message ?: "")
                AppLogger.i("FaceIndex", "FACE_LOCK_REACQUIRE: user chose $c for ${e.reason}; rerunning the edit under the lock")
                decision = DbBackup.Decision(e.reason, c)
            }
        }
    }

    private suspend fun backupBeforeFaceEdit(reason: String): Long? {
        if (!DbBackup.preEditBackup(context, db, reason)) return null
        val bytes = java.io.File(context.filesDir, DbBackup.BACKUP_DIR).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        AppLogger.i("FaceIndex", "FACE_EDIT_BACKUP: backup step before $reason done; backup folder total $bytes bytes")
        return bytes
    }

    /** Total size of the backup folder (shown to the user after edits that create a backup). */
    suspend fun backupFolderBytes(): Long = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        java.io.File(context.filesDir, DbBackup.BACKUP_DIR).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    /**
     * (a) Moves the faces the user selected on [sourceId] into ONE unnamed person (new, or [intoPersonId] if given).
     * Selected faces become confirmed anchors of that person and are learned as '아님' for the source.
     * Unselected faces stay and are not learned. Returns null if the backup failed or nothing could be moved.
     */
    suspend fun splitFacesToNewPerson(sourceId: Long, faceIds: Set<Long>, intoPersonId: Long? = null, allowedConfirmed: Set<Long>? = null): SplitCreateResult? = withEditLock {
        val source = dao.getPerson(sourceId) ?: return@withEditLock null
        if (source.unsorted == 1 || faceIds.isEmpty()) return@withEditLock null
        val backupBytes = backupBeforeFaceEdit("face_split") ?: return@withEditLock null
        val c = clusters()
        val now = System.currentTimeMillis()
        var targetId = -1L
        var moved = 0
        var learned = 0
        val uris = HashSet<String>()
        runInTransaction {
            targetId = intoPersonId?.takeIf { it != sourceId && dao.getPerson(it)?.unsorted == 0 }
                ?: dao.insertPerson(PersonEntity(createdAt = now))
            for (id in faceIds) {
                val f = dao.getFace(id) ?: continue
                if (f.personId != sourceId) {
                    AppLogger.w("FaceIndex", "FACE_SPLIT_STALE: face $id is no longer on person $sourceId; skipped")
                    continue
                }
                if (allowedConfirmed != null && f.confirmed == 1 && id !in allowedConfirmed) {
                    AppLogger.w("FaceIndex", "FACE_SPLIT_ANCHOR_PROTECTED: face $id is a confirmed face of person $sourceId and was not explicitly included; not moved, not learned as '아님'")
                    continue
                }
                cacheSubtract(c, f)
                dao.setFacePerson(f.id, targetId)
                dao.setConfirmed(f.id)
                if (f.orphaned == 1) dao.clearFaceOrphaned(f.id)
                if (f.aligned == 1) { inCache.add(f.id); c.add(targetId, FaceClustering.fromBytes(f.embedding)) }
                if (learnReject(c, sourceId, f, now)) learned++
                forgetReject(targetId, f)
                recordAssignmentForFace(f, targetId, source = "manual", path = "SPLIT_SELECTED", bestSim = Float.NaN, secondBestSim = Float.NaN, secondBestPersonId = sourceId, now = now)
                uris.add(f.photoUri)
                moved++
            }
            if (moved == 0) {
                if (intoPersonId == null) dao.deletePerson(targetId)
            } else {
                reloadRejects(c, targetId)
                refreshPhotos(uris)
            }
        }
        if (moved == 0) {
            AppLogger.w("FaceIndex", "FACE_SPLIT_CREATE: nothing moved from person $sourceId (${faceIds.size} selected)")
            return@withEditLock null
        }
        deleteIfEmptyUnnamed(sourceId)
        AppLogger.i("FaceIndex", "FACE_SPLIT_CREATE: person $sourceId -> unnamed person $targetId: moved $moved of ${faceIds.size} selected, confirmed as anchors of $targetId, source '아님' +$learned; unselected faces unchanged and not learned; backup folder $backupBytes bytes")
        SplitCreateResult(targetId, moved, learned, backupBytes)
    }

    private class Scored(val f: FaceEntity, val a: Float, val b: Float, val other: Float, val otherId: Long?, val dest: Long, val year: Int?)

    private suspend fun scoreFaces(sourceId: Long, targetId: Long?, anchors: AnchorSets): List<Scored> {
        val years = HashMap<String, Int?>()
        val src = anchors.byPerson[sourceId] ?: emptyList()
        val out = ArrayList<Scored>()
        for (f in dao.getFacesForPerson(sourceId)) {
            if (f.confirmed == 1 || f.aligned != 1 || f.orphaned != 0) continue
            val e = FaceClustering.fromBytes(f.embedding)
            val a = FaceSplitMath.topKMean(e, src)
            var bestOther = Float.NaN
            var bestOtherId: Long? = null
            var bestTarget = Float.NaN
            var bestTargetId: Long? = null
            for ((pid, list) in anchors.byPerson) {
                if (pid == sourceId || list.isEmpty()) continue
                val s = FaceSplitMath.topKMean(e, list)
                if (targetId != null) {
                    if (pid == targetId) { bestTarget = s; bestTargetId = pid; continue }
                }
                if (bestOther.isNaN() || s > bestOther) { bestOther = s; bestOtherId = pid }
            }
            if (targetId == null) { bestTarget = bestOther; bestTargetId = bestOtherId }
            out.add(Scored(f, a, bestTarget, if (targetId == null) Float.NaN else bestOther, if (targetId == null) null else bestOtherId, bestTargetId ?: -1L, yearOf(f.photoUri, years)))
        }
        return out
    }

    private suspend fun anchorYearInfo(sourceId: Long, anchors: AnchorSets): Triple<Map<Int, Int>, Int, List<Int>> {
        val years = HashMap<String, Int?>()
        val anchorYears = ArrayList<Int?>()
        val counts = java.util.TreeMap<Int, Int>()
        var unknown = 0
        for (f in dao.getFacesForPerson(sourceId)) {
            if (f.id !in anchors.anchorIds) continue
            val y = yearOf(f.photoUri, years)
            anchorYears.add(y)
            if (y == null) unknown++ else counts[y] = (counts[y] ?: 0) + 1
        }
        val faceYears = dao.getFacesForPerson(sourceId).map { yearOf(it.photoUri, years) }
        return Triple(counts, unknown, FaceSplitMath.missingYears(faceYears, anchorYears))
    }

    /**
     * (b) targetId != null: faces of [sourceId] that look like the unnamed/other person [targetId].
     * (c) targetId == null: general check, faces of [sourceId] that look clearly more like ANOTHER person's confirmed anchors.
     * '아님' memory is NOT used as comparison (it may be polluted).
     */
    suspend fun planSplitCleanup(sourceId: Long, targetId: Long?): SplitPlan? = mutex.withLock {
        val source = dao.getPerson(sourceId) ?: return@withLock null
        if (source.unsorted == 1) return@withLock null
        val t0 = System.currentTimeMillis()
        val anchors = anchorSets()
        val srcAnchors = anchors.byPerson[sourceId]?.size ?: 0
        val tgtAnchors = if (targetId == null) -1 else anchors.byPerson[targetId]?.size ?: 0
        val (yearCounts, unknownYears, missing) = anchorYearInfo(sourceId, anchors)
        val proposed = ArrayList<SplitCandidate>()
        val notIn = ArrayList<SplitCandidate>()
        val ambiguous = ArrayList<SplitCandidate>()
        var belowGate = 0; var marginSource = 0; var notBest = 0; var samePhotoN = 0; var samePhotoDup = 0; var protectedCount = 0
        val needsSrc = srcAnchors == 0
        val needsTgt = targetId != null && tgtAnchors <= 0
        val marginCounts = LinkedHashMap<Float, Int>()
        if (!needsSrc && !needsTgt) {
            val scored = scoreFaces(sourceId, targetId, anchors)
            protectedCount = dao.getFacesForPerson(sourceId).count { it.confirmed == 1 || it.aligned != 1 || it.orphaned != 0 }
            for (m in Limits.FACE_SPLIT_MARGIN_LOG_VALUES) {
                marginCounts[m] = scored.count { FaceSplitMath.judge(it.a, it.b, it.other, m) == FaceSplitMath.Verdict.PROPOSE }
            }
            val passed = ArrayList<Scored>()
            for (s in scored) {
                when (FaceSplitMath.judge(s.a, s.b, s.other)) {
                    FaceSplitMath.Verdict.PROPOSE -> passed.add(s)
                    FaceSplitMath.Verdict.BELOW_GATE, FaceSplitMath.Verdict.NO_TARGET_ANCHORS -> belowGate++
                    FaceSplitMath.Verdict.MARGIN_SOURCE -> {
                        marginSource++
                        if (!s.a.isNaN() && s.b > s.a) ambiguous.add(cand(s, "차이 부족"))
                    }
                    FaceSplitMath.Verdict.NOT_BEST_OTHER -> {
                        notBest++
                        ambiguous.add(cand(s, "다른 인물이 더 닮음"))
                    }
                }
            }
            // Same-photo rule (target N only): photos that already have ANY face of N; one candidate per photo.
            val nPhotos = if (targetId != null) dao.getFacesForPerson(targetId).map { it.photoUri }.toHashSet() else hashSetOf()
            val byPhoto = LinkedHashMap<String, MutableList<Scored>>()
            for (s in passed.sortedByDescending { it.b - (if (it.a.isNaN()) 0f else it.a) }) {
                if (targetId != null && s.f.photoUri in nPhotos) {
                    samePhotoN++
                    ambiguous.add(cand(s, "같은 사진에 이 아이 얼굴이 이미 있음"))
                    continue
                }
                byPhoto.getOrPut(s.f.photoUri) { ArrayList() }.add(s)
            }
            for ((_, list) in byPhoto) {
                list.forEachIndexed { i, s ->
                    if (targetId != null && i > 0) {
                        samePhotoDup++
                        ambiguous.add(cand(s, "같은 사진의 다른 후보"))
                    } else if (!s.a.isNaN() && s.a < FaceConfig.FACE_AUTO_ASSIGN_SIM) {
                        notIn.add(cand(s, "기준에도 없는 모습"))
                    } else proposed.add(cand(s, "제안"))
                }
            }
        }
        if (protectedCount > 0) AppLogger.i("FaceIndex", "FACE_SPLIT_PROTECTED: person $sourceId: $protectedCount confirmed/unaligned/orphaned faces not examined")
        if (marginSource > 0 || notBest > 0) AppLogger.i("FaceIndex", "FACE_SPLIT_MARGIN_SKIP: person $sourceId -> ${targetId ?: "any"}: $marginSource below margin ${Limits.FACE_SPLIT_MARGIN} vs source, $notBest where another person scored higher than N (rule: ${Limits.FACE_SPLIT_BEAT_ALL_RULE})")
        if (samePhotoN > 0 || samePhotoDup > 0) AppLogger.i("FaceIndex", "FACE_SPLIT_SAME_PHOTO_SKIP: $samePhotoN in photos that already have a face of person $targetId, $samePhotoDup extra candidates in the same photo -> '애매한 얼굴' (rule: ${Limits.FACE_SPLIT_SAME_PHOTO_RULE})")
        if (missing.isNotEmpty()) AppLogger.i("FaceIndex", "FACE_SPLIT_ANCHOR_YEARS_MISSING: person $sourceId has faces but no confirmed anchor in years $missing")
        if (targetId == null && !needsSrc) {
            // v1.0.26: FACE_CLEANUP_PLAN-style cause counters for the anchor-based general check.
            val all = dao.getFacesForPerson(sourceId).filter { it.confirmed != 1 && isEvidence(it) }
            val srcA = anchors.byPerson[sourceId] ?: emptyList()
            val rej = FaceClustering.RejectModel.of(dao.getRejectsForPerson(sourceId).map { FaceClustering.fromBytes(it.embedding) })
            var lowEq = 0; var likeRemovedEq = 0
            for (f in all) {
                val e = FaceClustering.fromBytes(f.embedding)
                val a = FaceSplitMath.topKMean(e, srcA)
                val r = rej.sim(e)
                if (a < FaceConfig.FACE_AUTO_ASSIGN_SIM) lowEq++
                if (!r.isNaN() && r >= a) likeRemovedEq++   // v1.0.27: counted independently of low
            }
            AppLogger.i("FaceIndex", "FACE_CLEANUP_PLAN: person $sourceId (${all.size} unconfirmed examined, anchor-based v1.0.27, low and likeRemoved counted independently); proposed=${proposed.size + notIn.size} (low=$lowEq: source anchor score < ${FaceConfig.FACE_AUTO_ASSIGN_SIM}, likeRemoved=$likeRemovedEq: '아님' memory >= source score, memory NOT used for proposals) in ${System.currentTimeMillis() - t0} ms")
        }
        AppLogger.i("FaceIndex", "FACE_SPLIT_PLAN: person $sourceId -> ${targetId ?: "any other person"}: sourceAnchors=$srcAnchors, targetAnchors=$tgtAnchors, topK=${Limits.FACE_SPLIT_TOP_K}, margin=${Limits.FACE_SPLIT_MARGIN} (approved), proposed=${proposed.size}, notInAnchors=${notIn.size}, ambiguous=${ambiguous.size}, belowGate=$belowGate, needsSourceAnchors=$needsSrc, needsTargetAnchors=$needsTgt, candidatesByMargin=${marginCounts.entries.joinToString(",") { "${it.key}:${it.value}" }}, anchorYears=$yearCounts, missingYears=$missing in ${System.currentTimeMillis() - t0} ms")
        val similarUnnamed = ArrayList<Long>()
        if (targetId != null) {
            val tgtA = anchors.byPerson[targetId] ?: emptyList()
            val persons = dao.getAllPersons().filter { it.unsorted == 0 }
            val names = persons.filter { it.name.isNullOrBlank() && it.id != sourceId && it.id != targetId }.map { it.id }.toHashSet()
            var rejected = 0
            val rejectedIds = ArrayList<Long>()
            if (tgtA.isNotEmpty() && names.isNotEmpty()) {
                val allFaces = dao.getAllFaces()
                val groups = allFaces.filter { it.personId in names && isEvidence(it) }.groupBy { it.personId }
                fun reverseScore(list: List<FloatArray>, other: List<FloatArray>): Float =
                    if (list.size == 1) other.maxOf { FaceClustering.cosine(list[0], it) }
                    else list.map { FaceSplitMath.topKMean(it, other) }.average().toFloat()
                for ((pid, fs) in groups) {
                    // Fragments without confirmed anchors use their aligned faces, so single-face fragments are found too.
                    val list = anchors.byPerson[pid]?.takeIf { it.isNotEmpty() } ?: fs.map { FaceClustering.fromBytes(it.embedding) }
                    val forward = tgtA.map { FaceSplitMath.topKMean(it, list) }.average().toFloat()
                    val reverse = reverseScore(list, tgtA)
                    if (maxOf(forward, reverse) < FaceConfig.FACE_CLUSTER_SIM) continue
                    var bestOther = Float.NEGATIVE_INFINITY
                    var bestOtherId: Long? = null
                    val namedOrSource = persons.filter { !it.name.isNullOrBlank() || it.id == sourceId }.map { it.id }.toHashSet()
                    for ((oid, oa) in anchors.byPerson) {
                        // Other unnamed fragments may be pieces of the same child, so only named persons and the source compete here.
                        if (oid == pid || oid == targetId || oa.isEmpty() || oid !in namedOrSource) continue
                        val sc = reverseScore(list, oa)
                        if (sc > bestOther) { bestOther = sc; bestOtherId = oid }
                    }
                    // v1.0.28: similar (>= 0.60) in both directions, or similar from the fragment to the target and the target is its most similar person.
                    val both = forward >= FaceConfig.FACE_CLUSTER_SIM && reverse >= FaceConfig.FACE_CLUSTER_SIM
                    val topOne = reverse >= FaceConfig.FACE_CLUSTER_SIM && reverse >= bestOther
                    if (both || topOne) {
                        similarUnnamed.add(pid)
                    } else {
                        rejected++
                        rejectedIds.add(pid)
                    }
                }
            }
            if (rejected > 0) AppLogger.i("FaceIndex", "FACE_SPLIT_SIMILAR_UNNAMED_SKIP: $rejected fragments not suggested for target $targetId: $rejectedIds; rule: >= ${FaceConfig.FACE_CLUSTER_SIM} in both directions, or fragment-to-target >= ${FaceConfig.FACE_CLUSTER_SIM} and target is top-1 among named persons and the source")
            if (similarUnnamed.isNotEmpty() || rejected > 0) AppLogger.i("FaceIndex", "FACE_SPLIT_SIMILAR_UNNAMED: target $targetId looks similar (>= ${FaceConfig.FACE_CLUSTER_SIM} in both directions, or top-1) to unnamed persons $similarUnnamed; $rejected skipped as inconsistent; suggest merging them first")
        }
        SplitPlan(sourceId, targetId, proposed.sortedByDescending { it.margin }, notIn, ambiguous, srcAnchors, tgtAnchors, yearCounts, unknownYears, missing, needsSrc, needsTgt, reindexRevision, similarUnnamed)
    }

    private fun cand(s: Scored, reason: String) = SplitCandidate(s.f.id, s.f.photoUri, s.a, s.b, s.other, s.otherId, s.dest.takeIf { it >= 0 }, s.year, reason)

    /**
     * Applies only the candidates the user checked. Moved faces get confirmed=0 and are NOT learned as '아님'
     * (only the faces directly selected in (a) are learned). Unchecked faces stay, with no learning and no confirmation.
     * Returns moved count, -1 stale preview, -2 backup failed.
     */
    suspend fun applySplitCleanup(plan: SplitPlan, checked: Set<Long>): Int = withEditLock {
        if (plan.revision != reindexRevision) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: split cleanup rejected (reindex ran)")
            return@withEditLock -1
        }
        val all = plan.proposed + plan.notInAnchors + plan.ambiguous
        val toMove = all.filter { it.faceId in checked && it.destPersonId != null }
        if (toMove.isEmpty()) {
            AppLogger.i("FaceIndex", "FACE_SPLIT_APPLY: person ${plan.sourceId}: nothing checked; nothing moved")
            return@withEditLock 0
        }
        if (backupBeforeFaceEdit(if (plan.isGeneral) "face_cleanup" else "face_split_cleanup") == null) return@withEditLock -2
        val c = clusters()
        val now = System.currentTimeMillis()
        var moved = 0
        var stale = 0
        val uris = HashSet<String>()
        runInTransaction {
            for (x in toMove) {
                val f = dao.getFace(x.faceId)
                val dest = x.destPersonId!!
                if (f == null || f.personId != plan.sourceId || f.confirmed == 1 || dao.getPerson(dest) == null) { stale++; continue }
                cacheSubtract(c, f)
                dao.setFacePerson(f.id, dest)
                if (f.aligned == 1) { inCache.add(f.id); c.add(dest, FaceClustering.fromBytes(f.embedding)) }
                recordAssignmentForFace(f, dest, source = "manual", path = if (plan.isGeneral) "CLEANUP_ANCHOR_CHECKED" else "SPLIT_CLEANUP_CHECKED", bestSim = x.simTarget, secondBestSim = x.simSource, secondBestPersonId = plan.sourceId, now = now)
                uris.add(f.photoUri)
                moved++
            }
            deleteIfEmptyUnnamed(plan.sourceId)
            refreshPhotos(uris)
        }
        AppLogger.i("FaceIndex", "FACE_SPLIT_APPLY: person ${plan.sourceId} -> ${plan.targetId ?: "destinations"}: checked=${checked.size}, moved=$moved, unchecked=${all.size - toMove.size} stayed without learning or confirmation, staleSkipped=$stale, learned '아님' +0")
        moved
    }

    /** "기준 얼굴로 저장": marks the given faces as confirmed anchors of their current person. */
    suspend fun confirmFacesAsAnchors(faceIds: Set<Long>): Int {
        var n = 0
        for (id in faceIds) { confirmFace(id); n++ }
        AppLogger.i("FaceIndex", "FACE_SPLIT_ANCHORS_SAVED: $n faces confirmed as anchors by the user")
        return n
    }


    // ======================= v1.0.27: confirm anchor saves, undo last batch, release anchors =======================

    data class AnchorCheck(
        val faceId: Long,
        val simTarget: Float,
        val otherPersonId: Long?,
        val otherLabel: String?,
        val simOther: Float,
        val warn: Boolean,
        /** v1.0.28: the target person has no confirmed anchors to compare with. */
        val noTargetAnchors: Boolean = false,
        /** v1.0.29: current person and confirmation state, to detect changes between checks. */
        val personId: Long = -1L,
        val confirmed: Int = 0
    )

    private class SavedAnchor(
        val faceId: Long, val personId: Long, val photoUri: String,
        val prevConfirmed: Int, val prevOrphaned: Int, val assignmentId: Long
    )

    private fun anchorPrefs() = context.getSharedPreferences("anchor_undo", Context.MODE_PRIVATE)

    private class AnchorBatch(val id: Long, val savedAt: Long, val faces: List<SavedAnchor>)

    data class AnchorBatchInfo(val id: Long, val savedAt: Long, val faceIds: List<Long>, val totalFaces: Int)

    private fun decodeAnchors(arr: org.json.JSONArray): List<SavedAnchor> =
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SavedAnchor(o.getLong("f"), o.getLong("p"), o.getString("u"), o.getInt("c"), o.getInt("o"), o.getLong("a"))
        }

    /** Newest batch first. Reads the single batch stored by v1.0.27/v1.0.28 when no history exists yet. */
    private fun loadAnchorHistory(): List<AnchorBatch> {
        return try {
            val raw = anchorPrefs().getString("history", null)
            if (raw != null) {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    AnchorBatch(o.getLong("id"), o.getLong("at"), decodeAnchors(o.getJSONArray("faces")))
                }
            } else {
                val old = anchorPrefs().getString("last", null) ?: return emptyList()
                val faces = decodeAnchors(org.json.JSONArray(old))
                if (faces.isEmpty()) emptyList() else listOf(AnchorBatch(1L, 0L, faces))
            }
        } catch (e: Exception) {
            AppLogger.e("FaceIndex", "FACE_ANCHOR_UNDO_READ_FAILED: saved undo record unreadable", e)
            emptyList()
        }
    }

    private fun storeAnchorHistory(history: List<AnchorBatch>) {
        val limit = Limits.FACE_ANCHOR_UNDO_HISTORY
        val counts = HashMap<Long?, Int>()
        val kept = history.filter { b ->
            val pid = b.faces.firstOrNull()?.personId
            val count = (counts[pid] ?: 0) + 1
            counts[pid] = count
            count <= limit
        }
        if (history.size > kept.size) {
            AppLogger.i("FaceIndex", "FACE_ANCHOR_HISTORY_TRIMMED: ${history.size - kept.size} oldest anchor-save records removed from undo history; keeping $limit per person (FACE_ANCHOR_UNDO_HISTORY, approved 2027-01-02 20:37 KST). Saved faces are unchanged")
        }
        val arr = org.json.JSONArray()
        for (b in kept) {
            val fa = org.json.JSONArray()
            for (s in b.faces) fa.put(org.json.JSONObject().put("f", s.faceId).put("p", s.personId).put("u", s.photoUri).put("c", s.prevConfirmed).put("o", s.prevOrphaned).put("a", s.assignmentId))
            arr.put(org.json.JSONObject().put("id", b.id).put("at", b.savedAt).put("faces", fa))
        }
        anchorPrefs().edit().putString("history", arr.toString()).remove("last").commit()
    }

    private val reanalysisPaths = setOf("CONFIRMED_KEPT", "ORPHAN_REUSED", "CONFIRMED_KEPT_UNMATCHED")
    private val undoMapLogSeen = HashSet<String>()
    private class UndoMatch(val face: FaceEntity?, val laterReanalysis: List<Long> = emptyList(), val reason: String = "")

    /** v1.0.30: reanalysis keeps the face and only appends preservation records; those are not user changes. */
    private class UnmappedUndo(val batchId: Long, val faceId: Long, val reason: String)

    private fun logUnmappedUndo(personId: Long, where: String, items: List<UnmappedUndo>) {
        if (items.isEmpty()) return
        val summary = items.groupBy { it.reason }.entries.joinToString(", ") { (reason, list) ->
            "$reason=${list.size} faceIds=${list.map { it.faceId }}"
        }
        AppLogger.w("FaceIndex", "FACE_ANCHOR_UNDO_UNMAPPED: person $personId $where: ${items.size} undo entries cannot be mapped; batchIds=${items.map { it.batchId }.distinct()}; $summary")
    }

    private suspend fun resolveUndo(s: SavedAnchor): UndoMatch {
        val f = dao.getFace(s.faceId) ?: return UndoMatch(null, reason = "face_missing")
        if (f.photoUri != s.photoUri) return UndoMatch(null, reason = "photo_changed")
        if (f.personId != s.personId) return UndoMatch(null, reason = "person_changed")
        val original = dao.getAssignmentsForFace(f.id).firstOrNull { it.id == s.assignmentId }
        if (original == null) return UndoMatch(null, reason = "original_assignment_missing")
        val later = dao.getAssignmentsForFace(f.id).filter { it.id > s.assignmentId }.sortedBy { it.id }
        val changed = later.firstOrNull {
            it.path !in reanalysisPaths || it.personId != s.personId || (it.photoUri.isNotEmpty() && it.photoUri != s.photoUri)
        }
        if (changed != null) return UndoMatch(null, reason = "later_change")
        return UndoMatch(f, later.map { it.id })
    }

    private suspend fun undoableFaces(b: AnchorBatch, personId: Long, unmapped: MutableList<UnmappedUndo>): List<Long> {
        val out = ArrayList<Long>()
        for (s in b.faces) {
            if (s.personId != personId) continue
            val m = resolveUndo(s)
            if (m.face != null) out.add(m.face.id)
            else {
                val key = "${b.id}:${s.faceId}:${m.reason}"
                if (undoMapLogSeen.add(key)) unmapped.add(UnmappedUndo(b.id, s.faceId, m.reason))
            }
        }
        return out
    }

    /** v1.0.27: compares each selected face with the target person's other anchors and with every other person. */
    suspend fun checkAnchorCandidates(personId: Long, faceIds: Set<Long>): List<AnchorCheck> = mutex.withLock {
        val anchors = anchorSets()
        val all = dao.getAllFaces()
        val persons = dao.getAllPersons().filter { it.unsorted == 0 }.associateBy { it.id }
        val byPerson = all.groupBy { it.personId }
        fun refs(pid: Long): List<FloatArray> {
            val a = (byPerson[pid] ?: emptyList()).filter { it.id in anchors.anchorIds }
            if (a.isNotEmpty()) return a.map { FaceClustering.fromBytes(it.embedding) }
            // v1.0.28: do not fall back to the target's unconfirmed faces; they may contain other children.
            return emptyList()
        }
        val targetFaces = (byPerson[personId] ?: emptyList()).filter { it.id in anchors.anchorIds }
        val target = refs(personId)
        val others = persons.keys.filter { it != personId }.mapNotNull { pid -> anchors.byPerson[pid]?.let { pid to it } }
        val out = ArrayList<AnchorCheck>()
        for (id in faceIds) {
            val f = dao.getFace(id) ?: continue
            val e = FaceClustering.fromBytes(f.embedding)
            // v1.0.29: use every confirmed anchor of the target except the face itself.
            val t = if (f.id in anchors.anchorIds && f.personId == personId)
                FaceSplitMath.topKMean(e, targetFaces.filter { it.id != f.id }.map { FaceClustering.fromBytes(it.embedding) })
            else FaceSplitMath.topKMean(e, target)
            var best = Float.NaN
            var bestId: Long? = null
            for ((pid, list) in others) {
                val s = FaceSplitMath.topKMean(e, list)
                if (best.isNaN() || s > best) { best = s; bestId = pid }
            }
            val warn = !best.isNaN() && (if (t.isNaN()) best >= FaceConfig.FACE_AUTO_ASSIGN_SIM else best > t)
            val p = bestId?.let { persons[it] }
            val label = p?.let { it.name?.takeIf { n -> n.isNotBlank() } ?: "이름 없음 ${it.id}" }
            out.add(AnchorCheck(id, t, bestId, label, best, warn, noTargetAnchors = target.isEmpty(), personId = f.personId, confirmed = f.confirmed))
        }
        if (target.isEmpty()) AppLogger.w("FaceIndex", "FACE_ANCHOR_NO_TARGET_ANCHORS: person $personId has no other confirmed anchors; unconfirmed faces not used for comparison; warning uses ${others.size} other persons' confirmed anchors where available (>= ${FaceConfig.FACE_AUTO_ASSIGN_SIM})")
        val warned = out.count { it.warn }
        if (warned > 0) AppLogger.w("FaceIndex", "FACE_ANCHOR_SAVE_WARNING: person $personId: $warned of ${out.size} selected faces look more like another person")
        out
    }

    /** v1.0.28: faces of a person that are not anchors yet, grouped by capture year. v1.0.29: includes previously confirmed faces that are not current anchors (legacy, move-excluded). */
    suspend fun anchorFacesByYear(personId: Long): List<Pair<Int?, List<FaceEntity>>> = mutex.withLock {
        val cache = HashMap<String, Int?>()
        val groups = LinkedHashMap<Int?, MutableList<FaceEntity>>()
        val anchors = anchorSets()
        var previous = 0
        for (f in dao.getFacesForPerson(personId)) {
            if (f.id in anchors.anchorIds || !isEvidence(f)) continue
            if (f.confirmed == 1) previous++
            groups.getOrPut(yearOf(f.photoUri, cache)) { ArrayList() }.add(f)
        }
        val sorted = groups.entries.sortedWith(compareBy<Map.Entry<Int?, MutableList<FaceEntity>>> { it.key == null }.thenBy { it.key ?: 0 })
        AppLogger.i("FaceIndex", "FACE_ANCHOR_BY_YEAR: person $personId: ${groups.values.sumOf { it.size }} non-anchor faces in ${groups.size} year groups (previously confirmed, not anchors: $previous)")
        sorted.map { it.key to it.value.toList() }
    }

    /** Saves the faces the user confirmed on the confirmation screen, as one batch that can be undone. */
    suspend fun saveAnchorBatch(personId: Long, faceIds: Set<Long>): Int = mutex.withLock {
        val person = dao.getPerson(personId) ?: return@withLock 0
        if (person.unsorted == 1) return@withLock 0
        val c = clusters()
        val saved = ArrayList<SavedAnchor>()
        runInTransaction {
            for (id in faceIds) {
                val f = dao.getFace(id)
                if (f == null || f.personId != personId) {
                    AppLogger.w("FaceIndex", "FACE_ANCHOR_SAVE_STALE: face $id is no longer on person $personId; not saved")
                    continue
                }
                dao.setConfirmed(id)
                if (f.orphaned == 1) dao.clearFaceOrphaned(id)
                if (f.aligned == 1 && inCache.add(f.id)) c.add(f.personId, FaceClustering.fromBytes(f.embedding))
                recordAssignmentForFace(f, f.personId, source = "manual", path = "MANUAL_CONFIRM")
                val a = dao.getLatestAssignmentForFace(id)!!
                saved.add(SavedAnchor(id, personId, f.photoUri, f.confirmed, f.orphaned, a.id))
            }
        }
        if (saved.isNotEmpty()) {
            val history = loadAnchorHistory()
            val nextId = maxOf(anchorPrefs().getLong("next", 0L), (history.maxOfOrNull { it.id } ?: 0L) + 1L)
            anchorPrefs().edit().putLong("next", nextId + 1L).commit()
            storeAnchorHistory(listOf(AnchorBatch(nextId, System.currentTimeMillis(), saved)) + history)
        }
        AppLogger.i("FaceIndex", "FACE_SPLIT_ANCHORS_SAVED: ${saved.size} faces confirmed as anchors of person $personId by the user after confirmation screen")
        saved.size
    }

    /** Recent anchor saves for [personId] that still have faces which can be undone, newest first. */
    suspend fun anchorSaveHistory(personId: Long): List<AnchorBatchInfo> = mutex.withLock {
        val out = ArrayList<AnchorBatchInfo>()
        val unmapped = ArrayList<UnmappedUndo>()
        for (b in loadAnchorHistory()) {
            val ids = undoableFaces(b, personId, unmapped)
            if (ids.isNotEmpty()) out.add(AnchorBatchInfo(b.id, b.savedAt, ids, b.faces.size))
        }
        logUnmappedUndo(personId, "history", unmapped)
        out
    }

    /** Faces of the most recent undoable batch for [personId]. */
    suspend fun lastAnchorBatch(personId: Long): List<Long> = mutex.withLock {
        val unmapped = ArrayList<UnmappedUndo>()
        var result = emptyList<Long>()
        for (b in loadAnchorHistory()) {
            val ids = undoableFaces(b, personId, unmapped)
            if (ids.isNotEmpty()) { result = ids; break }
        }
        logUnmappedUndo(personId, "last", unmapped)
        result
    }

    suspend fun undoLastAnchorBatch(personId: Long): Int = mutex.withLock {
        val history = loadAnchorHistory()
        val unmapped = ArrayList<UnmappedUndo>()
        val b = history.firstOrNull { it.faces.any { s -> s.personId == personId } && undoableFaces(it, personId, unmapped).isNotEmpty() }
            ?: history.firstOrNull { it.faces.any { s -> s.personId == personId } }
            ?: run {
                logUnmappedUndo(personId, "last", unmapped)
                return@withLock 0
            }
        undoBatchLocked(history, b, personId, unmapped)
    }

    suspend fun undoAnchorBatch(personId: Long, batchId: Long): Int = mutex.withLock {
        val history = loadAnchorHistory()
        val b = history.firstOrNull { it.id == batchId && it.faces.any { s -> s.personId == personId } } ?: return@withLock 0
        undoBatchLocked(history, b, personId)
    }

    /** Restores the faces of one batch to their state before saving. Faces stay with the same person; nothing is learned as '아님'. */
    private suspend fun undoBatchLocked(history: List<AnchorBatch>, b: AnchorBatch, personId: Long, scanned: List<UnmappedUndo> = emptyList()): Int {
        var n = 0
        var skipped = 0
        val retained = ArrayList<SavedAnchor>()
        val newer = history.takeWhile { it.id != b.id }
        runInTransaction {
            val unmapped = ArrayList<UnmappedUndo>(scanned.filter { it.batchId != b.id })
            for (s in b.faces) {
                val m = resolveUndo(s)
                val f = m.face
                if (f == null) {
                    skipped++
                    unmapped.add(UnmappedUndo(b.id, s.faceId, m.reason))
                    val current = dao.getFace(s.faceId)
                    // A later save of the same face is still in history: keep this record so it can be undone after that later save.
                    if (current != null && current.personId == s.personId && current.photoUri == s.photoUri &&
                        newer.any { nb -> nb.faces.any { it.faceId == s.faceId && it.assignmentId > s.assignmentId } }) retained.add(s)
                    continue
                }
                // If reanalysis no longer found the face, keep it orphaned so it does not duplicate a newly detected face.
                val orphaned = if (m.laterReanalysis.isNotEmpty() && f.orphaned == 1) 1 else s.prevOrphaned
                dao.setConfirmedAndOrphaned(f.id, s.prevConfirmed, orphaned)
                for (id in m.laterReanalysis) dao.deleteAssignment(id)
                dao.deleteAssignment(s.assignmentId)
                if (m.laterReanalysis.isNotEmpty()) {
                    AppLogger.i("FaceIndex", "FACE_ANCHOR_UNDO_REINDEX: batch ${b.id} face ${s.faceId} -> ${f.id}; removed ${m.laterReanalysis.size} reanalysis records; orphaned=$orphaned")
                }
                n++
            }
            logUnmappedUndo(personId, "undo batch ${b.id}", unmapped)
        }
        clustering = null
        storeAnchorHistory(history.flatMap { h ->
            if (h.id != b.id) listOf(h)
            else if (retained.isNotEmpty()) listOf(AnchorBatch(b.id, b.savedAt, retained))
            else emptyList()
        })
        if (retained.isNotEmpty()) AppLogger.i("FaceIndex", "FACE_ANCHOR_UNDO_RETAINED: batch ${b.id}: ${retained.size} faces were saved again later; kept for undo after the later save is undone")
        AppLogger.i("FaceIndex", "FACE_ANCHOR_UNDO: person $personId batch ${b.id}: $n faces restored to their state before that anchor save, $skipped stale faces skipped; faces stayed on the same person, learned '아님' +0")
        return n
    }

    /** Per-face "기준 해제": the face stays with its person but is no longer a confirmed anchor. */
    suspend fun releaseAnchor(faceId: Long): Boolean = mutex.withLock {
        val f = dao.getFace(faceId) ?: return@withLock false
        if (f.confirmed != 1) return@withLock false
        runInTransaction {
            dao.setConfirmedAndOrphaned(f.id, 0, f.orphaned)
            recordAssignmentForFace(f, f.personId, source = "manual", path = "ANCHOR_RELEASED")
        }
        clustering = null
        AppLogger.i("FaceIndex", "FACE_ANCHOR_RELEASED: face $faceId of person ${f.personId} is no longer an anchor; stays on the same person, learned '아님' +0")
        true
    }

    /** Select screen order: faces from photos where this person has 2+ faces first (likely a wrong face), then the rest. */
    suspend fun facesForSelection(personId: Long): List<FaceEntity> = mutex.withLock {
        val faces = dao.getFacesForPerson(personId)
        val counts = faces.groupingBy { it.photoUri }.eachCount()
        val (multi, single) = faces.partition { (counts[it.photoUri] ?: 0) >= 2 }
        AppLogger.i("FaceIndex", "FACE_SELECT_ORDER: person $personId: ${multi.size} faces from photos with 2+ faces of this person shown first, ${single.size} others")
        multi.sortedBy { it.photoUri } + single
    }

    // ======================= v1.0.32: move all "not this person" faces, grouped by similarity =======================

    data class MultiFaceRisk(
        val faceId: Long,
        val simSource: Float,
        /** Confirmed anchor of the source, or source score >= FACE_MULTI_SPLIT_SOURCE_WARN_SIM. Starts excluded. */
        val warn: Boolean,
        val confirmedAnchor: Boolean,
        val unaligned: Boolean
    )

    data class MultiGroup(
        val faceIds: List<Long>,
        val singleton: Boolean,
        /** No dated source anchor within +/-1 year of some dated face, or a face without a capture date. */
        val warnYoung: Boolean,
        val similarExisting: List<Pair<Long, String>>
    )

    data class MultiSplitPlan(
        val sourceId: Long,
        val selected: List<Long>,
        val risks: List<MultiFaceRisk>,
        val groups: List<MultiGroup>,
        val unsorted: List<Long>,
        val noSourceAnchors: Boolean,
        val sourceAnchorCount: Int
    ) {
        val defaultExcluded: Set<Long> get() = risks.filter { it.warn }.map { it.faceId }.toSet()
    }

    data class MultiSplitResult(
        val opId: Long,
        val moved: Int,
        val groups: Int,
        val singletons: Int,
        val unsorted: Int,
        val learned: Int,
        val skipped: Int,
        val backupBytes: Long,
        val createdPersonIds: List<Long>
    )

    data class SimilarCandidate(
        val faceId: Long,
        val destPersonId: Long,
        val simSource: Float,
        val simDest: Float,
        val margin: Float,
        val precheck: Boolean,
        val nearbyAnchors: Int,
        val reason: String
    )

    data class SimilarSplitPlan(
        val sourceId: Long,
        val moveOpId: Long,
        val candidates: List<SimilarCandidate>,
        val ambiguous: List<SimilarCandidate>,
        val blockedNoAnchors: Boolean,
        val revision: Long,
        val destinationNames: Map<Long, String> = emptyMap()
    ) {
        val prechecked: Set<Long> get() = candidates.filter { it.precheck }.map { it.faceId }.toSet()
    }

    data class MultiUndoInfo(val opId: Long, val kind: String, val createdAt: Long, val faces: Int, val restorable: Int = faces) {
        val nothingToUndo: Boolean get() = restorable == 0
    }

    enum class MultiMoveFailure(val message: String) {
        GROUPING("얼굴을 묶지 못했어요. 로그를 확인해 주세요."),
        BACKUP("백업에 실패해서 얼굴을 옮기지 않았어요. 저장 공간을 확인한 뒤 다시 시도해 주세요."),
        MOVE("얼굴을 옮기지 못했어요. 얼굴 상태가 바뀌었거나 오류가 생겼을 수 있어요. 다시 확인해 주세요."),
        NO_ANCHORS("기준 얼굴이 없어서 얼굴을 옮기지 않았어요. 먼저 기준 얼굴을 저장해 주세요."),
        TARGET_CHANGED("추가할 아이의 상태가 바뀌어서 얼굴을 옮기지 않았어요. 다시 골라 주세요.")
    }

    class MultiMoveFailureReport {
        @Volatile var value: MultiMoveFailure = MultiMoveFailure.MOVE
        fun report(f: MultiMoveFailure) { value = f }
    }

    private class MultiFaceRec(
        val faceId: Long, val photoUri: String, val prevPerson: Long, val prevConfirmed: Int, val prevOrphaned: Int,
        val newPerson: Long, val assignmentId: Long, val rejectId: Long
    )
    private class MultiPersonRec(val personId: Long, val created: Boolean, val faceIds: List<Long>, val singleton: Boolean)
    private class MultiOp(
        val id: Long, val sourceId: Long, val kind: String, val createdAt: Long, val parentOp: Long,
        val faces: List<MultiFaceRec>, val persons: List<MultiPersonRec>
    )

    private fun sqlDb() = db.openHelper.writableDatabase

    private fun ensureMultiTables() {
        val s = sqlDb()
        s.execSQL("CREATE TABLE IF NOT EXISTS multi_split_ops (id INTEGER PRIMARY KEY AUTOINCREMENT, sourceId INTEGER NOT NULL, kind TEXT NOT NULL, createdAt INTEGER NOT NULL, parentOp INTEGER NOT NULL, undone INTEGER NOT NULL DEFAULT 0, payload TEXT NOT NULL)")
        s.execSQL("CREATE TABLE IF NOT EXISTS multi_split_persons (personId INTEGER PRIMARY KEY, sourceId INTEGER NOT NULL, singleton INTEGER NOT NULL)")
    }

    private fun encodeOp(faces: List<MultiFaceRec>, persons: List<MultiPersonRec>): String {
        val f = org.json.JSONArray()
        for (x in faces) f.put(org.json.JSONObject().put("f", x.faceId).put("u", x.photoUri).put("p", x.prevPerson).put("c", x.prevConfirmed).put("o", x.prevOrphaned).put("n", x.newPerson).put("a", x.assignmentId).put("r", x.rejectId))
        val p = org.json.JSONArray()
        for (x in persons) p.put(org.json.JSONObject().put("p", x.personId).put("c", x.created).put("s", x.singleton).put("f", org.json.JSONArray(x.faceIds)))
        return org.json.JSONObject().put("faces", f).put("persons", p).toString()
    }

    private fun decodeOp(id: Long, sourceId: Long, kind: String, createdAt: Long, parentOp: Long, payload: String): MultiOp {
        val o = org.json.JSONObject(payload)
        val fa = o.getJSONArray("faces")
        val faces = (0 until fa.length()).map { i ->
            val x = fa.getJSONObject(i)
            MultiFaceRec(x.getLong("f"), x.getString("u"), x.getLong("p"), x.getInt("c"), x.getInt("o"), x.getLong("n"), x.getLong("a"), x.getLong("r"))
        }
        val pa = o.getJSONArray("persons")
        val persons = (0 until pa.length()).map { i ->
            val x = pa.getJSONObject(i)
            val ids = x.getJSONArray("f")
            MultiPersonRec(x.getLong("p"), x.getBoolean("c"), (0 until ids.length()).map { ids.getLong(it) }, x.getBoolean("s"))
        }
        return MultiOp(id, sourceId, kind, createdAt, parentOp, faces, persons)
    }

    private fun loadMultiOps(sourceId: Long? = null): List<MultiOp> {
        ensureMultiTables()
        val out = ArrayList<MultiOp>()
        val sql = if (sourceId == null) "SELECT id, sourceId, kind, createdAt, parentOp, payload FROM multi_split_ops WHERE undone = 0 ORDER BY id DESC"
        else "SELECT id, sourceId, kind, createdAt, parentOp, payload FROM multi_split_ops WHERE undone = 0 AND sourceId = ? ORDER BY id DESC"
        val args = if (sourceId == null) emptyArray<String>() else arrayOf(sourceId.toString())
        sqlDb().query(sql, args).use { c ->
            while (c.moveToNext()) {
                try {
                    out.add(decodeOp(c.getLong(0), c.getLong(1), c.getString(2), c.getLong(3), c.getLong(4), c.getString(5)))
                } catch (e: Exception) {
                    AppLogger.e("FaceIndex", "FACE_MULTI_SPLIT_UNDO_READ_FAILED: undo record ${c.getLong(0)} unreadable", e)
                }
            }
        }
        return out
    }

    private fun insertMultiOp(sourceId: Long, kind: String, parentOp: Long, faces: List<MultiFaceRec>, persons: List<MultiPersonRec>): Long {
        ensureMultiTables()
        val s = sqlDb()
        s.execSQL(
            "INSERT INTO multi_split_ops (sourceId, kind, createdAt, parentOp, undone, payload) VALUES (?, ?, ?, ?, 0, ?)",
            arrayOf<Any>(sourceId, kind, System.currentTimeMillis(), parentOp, encodeOp(faces, persons))
        )
        var id = -1L
        s.query("SELECT last_insert_rowid()").use { c -> if (c.moveToFirst()) id = c.getLong(0) }
        val keep = Limits.FACE_MULTI_SPLIT_UNDO_HISTORY
        val ids = ArrayList<Long>()
        var finished = 0
        s.query("SELECT COUNT(*) FROM multi_split_ops WHERE sourceId = ? AND undone != 0", arrayOf(sourceId.toString())).use { c -> if (c.moveToFirst()) finished = c.getInt(0) }
        if (finished > 0) {
            s.execSQL("DELETE FROM multi_split_ops WHERE sourceId = ? AND undone != 0", arrayOf<Any>(sourceId))
            AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_UNDO_FINISHED_REMOVED: person $sourceId: $finished already undone or skipped records removed; they do not count toward the undo history of $keep")
        }
        s.query("SELECT id FROM multi_split_ops WHERE sourceId = ? AND undone = 0 ORDER BY id DESC", arrayOf(sourceId.toString())).use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
        if (ids.size > keep) {
            val old = ids.drop(keep)
            for (o in old) s.execSQL("DELETE FROM multi_split_ops WHERE id = ?", arrayOf<Any>(o))
            AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_UNDO_TRIMMED: person $sourceId: ${old.size} oldest undo records removed; keeping $keep (FACE_MULTI_SPLIT_UNDO_HISTORY, approved by user 2027-01-02 23:58 KST)")
        }
        return id
    }

    private suspend fun takenYear(uri: String, cache: HashMap<String, Int?>): Int? {
        if (cache.containsKey(uri)) return cache[uri]
        val t = db.photoDao().getPhotoByUri(uri)?.dateTaken
        val y = if (t == null || t <= 0L) null else java.util.Calendar.getInstance().apply { timeInMillis = t }.get(java.util.Calendar.YEAR)
        cache[uri] = y
        return y
    }

    private suspend fun sourceAnchorYears(sourceId: Long, anchors: AnchorSets): List<Int?> {
        val byId = dao.getFacesForPerson(sourceId).associateBy { it.id }
        val cache = HashMap<String, Int?>()
        val out = ArrayList<Int?>()
        for (id in anchors.anchorIds) {
            val f = byId[id] ?: continue
            out.add(takenYear(f.photoUri, cache))
        }
        return out
    }

    private fun nearbyCount(year: Int?, anchorYears: List<Int?>): Int {
        if (year == null) return 0
        val w = Limits.FACE_SPLIT_PRECHECK_NEARBY_YEARS
        return anchorYears.count { it != null && kotlin.math.abs(it - year) <= w }
    }

    private fun personLabel(p: PersonEntity) = p.name?.takeIf { it.isNotBlank() } ?: "이름 없음 ${p.id}"

    /** Groups the selected faces and marks faces that may be the source person. Nothing is changed. */
    private class PlanCache(
        val sourceId: Long,
        val faceIds: Set<Long>,
        val raw: List<List<Long>>,
        val orphanSingles: List<Long>,
        val base: MultiSplitPlan,
        val young: Map<Long, Boolean>,
        val persons: List<Pair<Long, String>>,
        val scores: Map<Long, FloatArray>,
        val groups: HashMap<List<Long>, MultiGroup>
    )
    private var planCache: PlanCache? = null

    private fun buildCachedGroups(c: PlanCache, detached: Set<Long>): Pair<List<MultiGroup>, Int> {
        val regrouped = ArrayList<List<Long>>()
        for (g in c.raw) {
            val stay = g.filter { it !in detached }
            if (stay.isNotEmpty()) regrouped.add(stay)
            for (id in g) if (id in detached) regrouped.add(listOf(id))
        }
        for (id in c.orphanSingles) regrouped.add(listOf(id))
        var computed = 0
        val out = regrouped.sortedBy { it.first() }.map { g ->
            c.groups[g] ?: run {
                computed++
                val similar = ArrayList<Pair<Long, String>>()
                val members = g.mapNotNull { c.scores[it] }
                if (members.isNotEmpty()) {
                    for (pi in c.persons.indices) {
                        var sum = 0f
                        for (m in members) sum += m[pi]
                        val score = sum / members.size
                        if (score >= Limits.FACE_MULTI_SPLIT_CLUSTER_SIM) similar.add(c.persons[pi])
                    }
                }
                MultiGroup(g, g.size == 1, g.any { c.young[it] == true }, similar).also { c.groups[g] = it }
            }
        }
        return out to computed
    }

    /** Instant local split of the shown groups. The deferred recalculation refines the hints afterwards. */
    fun detachPreview(plan: MultiSplitPlan, faceId: Long): MultiSplitPlan {
        val out = ArrayList<MultiGroup>()
        for (g in plan.groups) {
            if (faceId in g.faceIds && g.faceIds.size > 1) {
                val rest = g.faceIds.filter { it != faceId }
                out.add(MultiGroup(rest, rest.size == 1, g.warnYoung, g.similarExisting))
                out.add(MultiGroup(listOf(faceId), true, g.warnYoung, g.similarExisting))
            } else out.add(g)
        }
        return plan.copy(groups = out.sortedBy { it.faceIds.first() })
    }

    /** Recomputes only groups changed by detaching, reusing the first calculation for everything else. */
    suspend fun detachMultiSplit(sourceId: Long, faceIds: Set<Long>, detached: Set<Long>): MultiSplitPlan? {
        val t0 = System.nanoTime()
        val result = mutex.withLock {
            val c = planCache
            if (c == null || c.sourceId != sourceId || c.faceIds != faceIds) null
            else {
                val (groups, computed) = buildCachedGroups(c, detached)
                AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_DETACH: person $sourceId: detached=${detached.size}, groups=${groups.size}, recomputedGroups=$computed, reusedGroups=${groups.size - computed}, ms=${(System.nanoTime() - t0) / 1_000_000}")
                c.base.copy(groups = groups)
            }
        }
        return result ?: planMultiSplit(sourceId, faceIds, detached)
    }

    suspend fun planMultiSplit(
        sourceId: Long,
        faceIds: Set<Long>,
        detached: Set<Long> = emptySet(),
        onProgress: ((Float) -> Unit)? = null
    ): MultiSplitPlan? = mutex.withLock {
        val source = dao.getPerson(sourceId) ?: return@withLock null
        if (source.unsorted == 1) return@withLock null
        val anchors = anchorSets()
        val srcAnchors = anchors.byPerson[sourceId] ?: emptyList()
        val anchorYears = sourceAnchorYears(sourceId, anchors)
        val faces = faceIds.mapNotNull { dao.getFace(it) }.filter { it.personId == sourceId }.sortedBy { it.id }
        val risks = ArrayList<MultiFaceRisk>()
        for (f in faces) {
            val sim = if (srcAnchors.isEmpty() || !isEvidence(f)) Float.NaN else FaceSplitMath.topKMean(FaceClustering.fromBytes(f.embedding), srcAnchors)
            val anchor = f.id in anchors.anchorIds || f.confirmed == 1
            val warn = anchor || (!sim.isNaN() && sim >= Limits.FACE_MULTI_SPLIT_SOURCE_WARN_SIM)
            risks.add(MultiFaceRisk(f.id, sim, warn, anchor, f.aligned != 1))
        }
        val unsorted = faces.filter { it.aligned != 1 }.map { it.id }
        val clusterable = faces.filter { it.aligned == 1 && it.orphaned == 0 }
        val orphanSingles = faces.filter { it.aligned == 1 && it.orphaned == 1 }.map { it.id }
        var blocks = 0
        val cancelCtx = kotlinx.coroutines.currentCoroutineContext()
        val raw = MultiSplitMath.cluster(
            clusterable.map { MultiSplitMath.Item(it.id, it.photoUri, FaceClustering.fromBytes(it.embedding)) },
            onSamePhotoBlock = { _, _, _ -> blocks++ },
            checkCancelled = { cancelCtx.ensureActive() },
            onProgress = onProgress
        )
        val cache = HashMap<String, Int?>()
        val young = HashMap<Long, Boolean>()
        for (f in faces) {
            val y = takenYear(f.photoUri, cache)
            young[f.id] = y == null || nearbyCount(y, anchorYears) == 0
        }
        val persons = dao.getAllPersons().filter { it.unsorted == 0 && it.id != sourceId }
        val facesByPerson = dao.getAllFaces().groupBy { it.personId }
        val refs = ArrayList<Pair<Pair<Long, String>, List<FloatArray>>>()
        for (p in persons) {
            cancelCtx.ensureActive()
            val r = anchors.byPerson[p.id] ?: (facesByPerson[p.id] ?: emptyList()).filter { isEvidence(it) }.map { FaceClustering.fromBytes(it.embedding) }
            if (r.isNotEmpty()) refs.add((p.id to personLabel(p)) to r)
        }
        // Per-face scores let detaching recompute only the changed groups, without reading the database again.
        val scores = HashMap<Long, FloatArray>()
        for (f in faces) {
            cancelCtx.ensureActive()
            if (!isEvidence(f)) continue
            val e = FaceClustering.fromBytes(f.embedding)
            scores[f.id] = FloatArray(refs.size) { i -> FaceSplitMath.topKMean(e, refs[i].second) }
        }
        val base = MultiSplitPlan(sourceId, faces.map { it.id }, risks, emptyList(), unsorted, Limits.FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS && srcAnchors.isEmpty(), srcAnchors.size)
        val c = PlanCache(sourceId, faceIds, raw, orphanSingles, base, young, refs.map { it.first }, scores, HashMap())
        val (groups, _) = buildCachedGroups(c, detached)
        planCache = c
        val warned = risks.count { it.warn }
        val singles = raw.sumOf { g -> g.count { it in detached } }
        AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_CLUSTER: person $sourceId: selected=${faces.size}, groups=${groups.count { !it.singleton }}, singletons=${groups.count { it.singleton }}, detached=$singles, unsorted=${unsorted.size}, orphanedSingletons=${orphanSingles.size}, threshold=${Limits.FACE_MULTI_SPLIT_CLUSTER_SIM} average linkage, samePhotoBlocks=$blocks, sourceAnchors=${srcAnchors.size}, warnedSourceLike=$warned (>= ${Limits.FACE_MULTI_SPLIT_SOURCE_WARN_SIM} or confirmed anchor), youngWarnings=${groups.count { it.warnYoung }}")
        if (srcAnchors.isEmpty()) AppLogger.w("FaceIndex", "FACE_MULTI_SPLIT_BLOCKED_NO_ANCHORS: person $sourceId has no confirmed anchors; moving and candidate suggestions are blocked until anchors are saved")
        base.copy(groups = groups)
    }

    /**
     * Moves the included faces. [groups] are the groups shown to the user (after detaching).
     * Warned faces are moved only if they are in [included]; only moved faces that were not warned, or were warned and explicitly included, are learned as '아님'.
     * Moved faces are NOT confirmed as anchors. Unaligned faces go to the unsorted bucket.
     */
    suspend fun applyMultiSplit(
        sourceId: Long,
        groups: List<List<Long>>,
        included: Set<Long>,
        explicitlyIncludedWarned: Set<Long>,
        youngConfirmed: Set<Long> = emptySet(),
        failure: MultiMoveFailureReport? = null,
        existingTargetId: Long? = null
    ): MultiSplitResult? = withEditLock {
        failure?.report(MultiMoveFailure.MOVE)
        val source = dao.getPerson(sourceId) ?: return@withEditLock null
        if (source.unsorted == 1 || included.isEmpty()) return@withEditLock null
        if (existingTargetId != null) {
            val target = dao.getPerson(existingTargetId)
            if (target == null || target.id == sourceId || target.unsorted == 1 || !target.name.isNullOrBlank()) {
                AppLogger.w("FaceIndex", "FACE_ADD_EXISTING_TARGET_CHANGED: source $sourceId target $existingTargetId is missing, unsorted, the same person, or named; nothing moved")
                failure?.report(MultiMoveFailure.TARGET_CHANGED)
                return@withEditLock null
            }
        }
        val anchors = anchorSets()
        val srcAnchors = anchors.byPerson[sourceId] ?: emptyList()
        if (Limits.FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS && srcAnchors.isEmpty()) {
            AppLogger.w("FaceIndex", "FACE_MULTI_SPLIT_BLOCKED_NO_ANCHORS: person $sourceId has no confirmed anchors; nothing moved; save anchors first (FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS, approved by user 2027-01-02 23:58 KST)")
            failure?.report(MultiMoveFailure.NO_ANCHORS)
            return@withEditLock null
        }
        val youngFaceIds = HashSet<Long>()
        val anchorYearsForYoung = sourceAnchorYears(sourceId, anchors)
        val yearCache = HashMap<String, Int?>()
        for (g in groups) {
            val young = g.any { id ->
                val f = dao.getFace(id) ?: return@any false
                val y = takenYear(f.photoUri, yearCache)
                y == null || nearbyCount(y, anchorYearsForYoung) == 0
            }
            if (young) youngFaceIds.addAll(g)
        }
        val backupReason = if (existingTargetId != null) "face_add_existing" else "face_multi_split"
        if (backupBeforeFaceEdit(backupReason) == null) {
            AppLogger.w("FaceIndex", "FACE_MULTI_SPLIT_BACKUP_FAILED: person $sourceId: backup failed; nothing moved")
            failure?.report(MultiMoveFailure.BACKUP)
            return@withEditLock null
        }
        val c = clusters()
        val now = System.currentTimeMillis()
        val recs = ArrayList<MultiFaceRec>()
        val persons = ArrayList<MultiPersonRec>()
        val uris = HashSet<String>()
        var learned = 0
        var skipped = 0
        var unsortedMoved = 0
        var opId = -1L
        var youngSkippedLearn = 0
        ensureMultiTables()
        runInTransaction {
            suspend fun moveOne(f: FaceEntity, dest: Long, learn: Boolean) {
                val rejectBefore = dao.getRejectsForPerson(sourceId).map { it.id }.toHashSet()
                cacheSubtract(c, f)
                dao.setFacePerson(f.id, dest)
                if (f.confirmed == 1) dao.setConfirmedAndOrphaned(f.id, 0, f.orphaned)
                if (f.aligned == 1 && f.orphaned == 0 && !isUnsorted(dest)) { inCache.add(f.id); c.add(dest, FaceClustering.fromBytes(f.embedding)) }
                var rejectId = -1L
                if (learn && learnReject(c, sourceId, f, now)) {
                    learned++
                    rejectId = dao.getRejectsForPerson(sourceId).map { it.id }.filter { it !in rejectBefore }.maxOrNull() ?: -1L
                }
                recordAssignmentForFace(f, dest, source = "manual", path = "MULTI_SPLIT_SELECTED", bestSim = Float.NaN, secondBestSim = Float.NaN, secondBestPersonId = sourceId, now = now)
                val a = dao.getLatestAssignmentForFace(f.id)!!
                recs.add(MultiFaceRec(f.id, f.photoUri, sourceId, f.confirmed, f.orphaned, dest, a.id, rejectId))
                uris.add(f.photoUri)
            }
            val placed = HashSet<Long>()
            for (g in groups) {
                val members = ArrayList<FaceEntity>()
                for (id in g) {
                    if (id !in included || id in placed) continue
                    val f = dao.getFace(id)
                    if (f == null || f.personId != sourceId) { skipped++; continue }
                    if (f.aligned != 1) continue
                    members.add(f)
                }
                if (members.isEmpty()) continue
                val pid = existingTargetId ?: dao.insertPerson(PersonEntity(createdAt = now))
                val beforeGroup = recs.size
                for (f in members) {
                    val warned = f.confirmed == 1 || f.id in anchors.anchorIds || (isEvidence(f) && FaceSplitMath.topKMean(FaceClustering.fromBytes(f.embedding), srcAnchors) >= Limits.FACE_MULTI_SPLIT_SOURCE_WARN_SIM)
                    if (warned && f.id !in explicitlyIncludedWarned) {
                        AppLogger.w("FaceIndex", "FACE_SPLIT_ANCHOR_PROTECTED: face ${f.id} looks like person $sourceId or is a previously confirmed face of that person and was not explicitly included; not moved")
                        skipped++
                        continue
                    }
                    val youngGroup = g.any { it in youngFaceIds } && g.none { it in youngConfirmed }
                    if (youngGroup) youngSkippedLearn++
                    moveOne(f, pid, learn = !youngGroup)
                    placed.add(f.id)
                }
                val movedIds = recs.subList(beforeGroup, recs.size).map { it.faceId }
                if (existingTargetId != null) {
                    // Recorded once after all groups; the existing person is never deleted by undo.
                } else if (movedIds.isEmpty()) {
                    dao.deletePerson(pid)
                } else {
                    val singleton = movedIds.size == 1
                    persons.add(MultiPersonRec(pid, true, movedIds, singleton))
                    sqlDb().execSQL("INSERT OR REPLACE INTO multi_split_persons (personId, sourceId, singleton) VALUES (?, ?, ?)", arrayOf<Any>(pid, sourceId, if (singleton) 1 else 0))
                }
            }
            val unaligned = included.filter { it !in placed }.mapNotNull { dao.getFace(it) }.filter { it.personId == sourceId && it.aligned != 1 }
            if (unaligned.isNotEmpty()) {
                val bucket = unsortedBucket()
                for (f in unaligned) {
                    val warned = f.id in anchors.anchorIds
                    if (warned && f.id !in explicitlyIncludedWarned) {
                        AppLogger.w("FaceIndex", "FACE_SPLIT_ANCHOR_PROTECTED: unaligned face ${f.id} is a confirmed anchor of person $sourceId and was not explicitly included; not moved")
                        skipped++
                        continue
                    }
                    moveOne(f, bucket, learn = false)
                    unsortedMoved++
                    placed.add(f.id)
                }
            }
            if (recs.isNotEmpty()) {
                if (existingTargetId != null) {
                    val added = recs.filter { it.newPerson == existingTargetId }.map { it.faceId }
                    if (added.isNotEmpty()) persons.add(MultiPersonRec(existingTargetId, false, added, false))
                }
                refreshPhotos(uris)
                opId = insertMultiOp(sourceId, if (existingTargetId != null) "add_existing" else "move", 0L, recs, persons)
            }
        }
        if (recs.isEmpty()) {
            AppLogger.w("FaceIndex", "FACE_MULTI_SPLIT_APPLY: person $sourceId: nothing moved (skipped=$skipped)")
            return@withEditLock null
        }
        clustering = null
        planCache = null
        val bytes = java.io.File(context.filesDir, DbBackup.BACKUP_DIR).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_APPLY: person $sourceId op $opId: moved=${recs.size}, groups=${persons.count { !it.singleton }}, singletons=${persons.count { it.singleton }}, unsorted=$unsortedMoved, learned '아님' +$learned, skipped=$skipped, youngWarningNotLearned=$youngSkippedLearn, confirmed as anchors +0; existingTarget=$existingTargetId; backup folder $bytes bytes")
        MultiSplitResult(opId, recs.size, persons.count { !it.singleton }, persons.count { it.singleton }, unsortedMoved, learned, skipped, bytes, persons.map { it.personId })
    }

    private suspend fun planSimilarSplitLocked(sourceId: Long, moveOpId: Long): SimilarSplitPlan? {
        val op = loadMultiOps().firstOrNull { it.id == moveOpId && it.sourceId == sourceId && it.kind == "move" } ?: return null
        val anchors = anchorSets()
        val srcAnchors = anchors.byPerson[sourceId] ?: emptyList()
        if (Limits.FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS && srcAnchors.isEmpty()) {
            AppLogger.w("FaceIndex", "FACE_SIMILAR_SPLIT_BLOCKED_NO_ANCHORS: person $sourceId has no confirmed anchors; no candidates suggested (FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS, approved by user 2027-01-02 23:58 KST)")
            return SimilarSplitPlan(sourceId, moveOpId, emptyList(), emptyList(), true, reindexRevision)
        }
        val anchorYears = sourceAnchorYears(sourceId, anchors)
        val currentCreated = op.persons.filter { it.created }
        val earlier = ArrayList<MultiPersonRec>()
        val seenCreated = currentCreated.map { it.personId }.toHashSet()
        for (other in loadMultiOps(sourceId)) {
            if (other.id == op.id || other.kind != "move") continue
            for (p in other.persons) {
                if (!p.created || !seenCreated.add(p.personId)) continue
                val person = dao.getPerson(p.personId) ?: continue
                if (person.unsorted == 0 && person.id != sourceId && (person.name.isNullOrBlank() || anchors.byPerson[person.id].isNullOrEmpty())) earlier.add(p)
            }
        }
        val created = currentCreated + earlier
        val namedWithoutAnchors = earlier.count { p -> !dao.getPerson(p.personId)?.name.isNullOrBlank() }
        AppLogger.i("FaceIndex", "FACE_SIMILAR_SPLIT_REFERENCES: person $sourceId op $moveOpId: current split persons=${currentCreated.size}, earlier split persons=${earlier.size}, earlier named without saved anchors=$namedWithoutAnchors (compared using their faces)")
        val destIds = created.map { it.personId }.toHashSet()
        val refs = HashMap<Long, List<FloatArray>>()
        val sizes = HashMap<Long, Int>()
        val destPhotos = HashMap<Long, Set<String>>()
        for (p in created) {
            if (dao.getPerson(p.personId) == null) continue
            val fs = dao.getFacesForPerson(p.personId)
            refs[p.personId] = fs.filter { isEvidence(it) }.map { FaceClustering.fromBytes(it.embedding) }
            sizes[p.personId] = fs.size
            destPhotos[p.personId] = fs.map { it.photoUri }.toHashSet()
        }
        val others = anchors.byPerson.filterKeys { it != sourceId && it !in destIds }
        val cache = HashMap<String, Int?>()
        val passed = ArrayList<SimilarCandidate>()
        val ambiguous = ArrayList<SimilarCandidate>()
        var belowGate = 0; var marginSkip = 0; var notTop = 0; var examined = 0
        val sourceFaces = dao.getFacesForPerson(sourceId)
        for (f in sourceFaces) {
            if (f.confirmed == 1 || !isEvidence(f)) continue
            examined++
            val e = FaceClustering.fromBytes(f.embedding)
            val a = FaceSplitMath.topKMean(e, srcAnchors)
            var best = Float.NaN
            var bestId = -1L
            var second = Float.NaN
            for ((pid, list) in refs) {
                if (list.isEmpty()) continue
                val s = FaceSplitMath.topKMean(e, list)
                if (best.isNaN() || s > best) { second = best; best = s; bestId = pid }
                else if (second.isNaN() || s > second) second = s
            }
            if (bestId < 0) continue
            var bestOther = Float.NaN
            for ((_, list) in others) {
                val s = FaceSplitMath.topKMean(e, list)
                if (bestOther.isNaN() || s > bestOther) bestOther = s
            }
            when (FaceSplitMath.judge(a, best, bestOther, Limits.FACE_SPLIT_MARGIN)) {
                FaceSplitMath.Verdict.PROPOSE -> {}
                FaceSplitMath.Verdict.MARGIN_SOURCE -> { marginSkip++; continue }
                FaceSplitMath.Verdict.NOT_BEST_OTHER -> { notTop++; continue }
                else -> { belowGate++; continue }
            }
            val margin = best - a
            val year = takenYear(f.photoUri, cache)
            val near = nearbyCount(year, anchorYears)
            val tie = (!second.isNaN() && second == best) || (!bestOther.isNaN() && bestOther == best)
            val size = sizes[bestId] ?: 0
            val pre = margin >= Limits.FACE_SPLIT_PRECHECK_MARGIN &&
                size >= Limits.FACE_SPLIT_PRECHECK_MIN_CLUSTER &&
                year != null && near >= Limits.FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS && !tie
            val reason = when {
                pre -> "미리 체크"
                year == null -> "촬영일 없음"
                near < Limits.FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS -> "가까운 시기 기준 부족"
                size < Limits.FACE_SPLIT_PRECHECK_MIN_CLUSTER -> "혼자인 얼굴 묶음"
                tie -> "동점"
                else -> "차이 부족"
            }
            passed.add(SimilarCandidate(f.id, bestId, a, best, margin, pre, near, reason))
        }
        val photoOf = sourceFaces.associate { it.id to it.photoUri }
        val kept = ArrayList<SimilarCandidate>()
        var samePhoto = 0
        for ((dest, list) in passed.groupBy { it.destPersonId }) {
            val seen = HashSet<String>()
            for (x in list.sortedByDescending { it.margin }) {
                val uri = photoOf[x.faceId] ?: continue
                if (uri in (destPhotos[dest] ?: emptySet()) || !seen.add(uri)) {
                    samePhoto++
                    ambiguous.add(x.copy(precheck = false, reason = "같은 사진 규칙"))
                } else kept.add(x)
            }
        }
        AppLogger.i("FaceIndex", "FACE_SIMILAR_SPLIT_PLAN: person $sourceId op $moveOpId: examined=$examined, candidates=${kept.size}, prechecked=${kept.count { it.precheck }}, ambiguous=$samePhoto, belowGate=$belowGate, marginSkip=$marginSkip, notTop1=$notTop, margin=${Limits.FACE_SPLIT_MARGIN}, precheckMargin=${Limits.FACE_SPLIT_PRECHECK_MARGIN}, minCluster=${Limits.FACE_SPLIT_PRECHECK_MIN_CLUSTER}, nearby>=${Limits.FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS} within +/-${Limits.FACE_SPLIT_PRECHECK_NEARBY_YEARS}y")
        val destinationNames = HashMap<Long, String>()
        for (dest in (kept + ambiguous).map { it.destPersonId }.toSet()) {
            val name = dao.getPerson(dest)?.name?.takeIf { it.isNotBlank() }
            if (name != null) destinationNames[dest] = name
        }
        return SimilarSplitPlan(sourceId, moveOpId, kept.sortedByDescending { it.margin }, ambiguous, false, reindexRevision, destinationNames)
    }

    /** Candidate remaining faces of the source that look like one of the groups created by [moveOpId]. */
    suspend fun planSimilarSplit(sourceId: Long, moveOpId: Long): SimilarSplitPlan? = mutex.withLock {
        planSimilarSplitLocked(sourceId, moveOpId)
    }

    /** Moves only checked faces that are still candidates now. Returns moved count, -1 stale, -2 backup failed, -3 blocked. */
    suspend fun applySimilarSplit(plan: SimilarSplitPlan, checked: Set<Long>, precheckedShown: Set<Long>): Int = withEditLock {
        if (plan.revision != reindexRevision) {
            AppLogger.w("FaceIndex", "FACE_PREVIEW_STALE: similar split rejected (reindex ran)")
            return@withEditLock -1
        }
        val fresh = planSimilarSplitLocked(plan.sourceId, plan.moveOpId) ?: return@withEditLock -1
        if (fresh.blockedNoAnchors) return@withEditLock -3
        val allowedCandidates = fresh.candidates.associateBy { it.faceId }
        val shownDest = (plan.candidates + plan.ambiguous).associate { it.faceId to it.destPersonId }
        var destChanged = 0
        val toMove = checked.mapNotNull { id ->
            val now = allowedCandidates[id] ?: return@mapNotNull null
            val shown = shownDest[id]
            if (shown != null && shown != now.destPersonId) {
                destChanged++
                AppLogger.w("FaceIndex", "FACE_SIMILAR_SPLIT_DEST_CHANGED: face $id was shown for person $shown but now best matches ${now.destPersonId}; not moved")
                return@mapNotNull null
            }
            now
        }
        val dropped = checked.size - toMove.size
        val uncheckedPre = precheckedShown.count { it !in checked }
        AppLogger.i("FaceIndex", "FACE_SIMILAR_SPLIT_APPLY: person ${plan.sourceId} op ${plan.moveOpId}: precheckedShown=${precheckedShown.size}, precheckedUncheckedByUser=$uncheckedPre, checked=${checked.size}, droppedNotStillCandidates=$dropped, destinationChanged=$destChanged")
        if (toMove.isEmpty()) return@withEditLock 0
        if (backupBeforeFaceEdit("face_similar_split") == null) return@withEditLock -2
        val c = clusters()
        val now = System.currentTimeMillis()
        val recs = ArrayList<MultiFaceRec>()
        val uris = HashSet<String>()
        var stale = 0
        var opId = -1L
        ensureMultiTables()
        runInTransaction {
            for (x in toMove) {
                val f = dao.getFace(x.faceId)
                if (f == null || f.personId != plan.sourceId || f.confirmed == 1 || dao.getPerson(x.destPersonId) == null) { stale++; continue }
                cacheSubtract(c, f)
                dao.setFacePerson(f.id, x.destPersonId)
                if (f.aligned == 1 && f.orphaned == 0) { inCache.add(f.id); c.add(x.destPersonId, FaceClustering.fromBytes(f.embedding)) }
                recordAssignmentForFace(f, x.destPersonId, source = "manual", path = "MULTI_SPLIT_SIMILAR", bestSim = x.simDest, secondBestSim = x.simSource, secondBestPersonId = plan.sourceId, now = now)
                val a = dao.getLatestAssignmentForFace(f.id)!!
                recs.add(MultiFaceRec(f.id, f.photoUri, plan.sourceId, f.confirmed, f.orphaned, x.destPersonId, a.id, -1L))
                uris.add(f.photoUri)
            }
            if (recs.isNotEmpty()) {
                refreshPhotos(uris)
                val persons = recs.groupBy { it.newPerson }.map { (pid, list) -> MultiPersonRec(pid, false, list.map { it.faceId }, false) }
                opId = insertMultiOp(plan.sourceId, "similar", plan.moveOpId, recs, persons)
            }
        }
        if (recs.isEmpty()) return@withEditLock 0
        clustering = null
        AppLogger.i("FaceIndex", "FACE_SIMILAR_SPLIT_APPLY: person ${plan.sourceId} undo op $opId: moved=${recs.size}, staleSkipped=$stale, confirmed +0, learned '아님' +0")
        recs.size
    }

    private val multiReanalysisPaths = setOf("REINDEX_KEPT", "REINDEX_MOVE_DEFERRED", "REINDEX_UNALIGNED_KEPT", "CONFIRMED_KEPT", "ORPHAN_REUSED", "CONFIRMED_KEPT_UNMATCHED")

    /** Faces of this operation that undo can still restore. Stops after [limit]. */
    private suspend fun countRestorable(op: MultiOp, limit: Int = Int.MAX_VALUE): Int {
        var n = 0
        for (r in op.faces) {
            val f = dao.getFace(r.faceId) ?: continue
            if (f.personId != r.newPerson || f.photoUri != r.photoUri) continue
            val assignments = dao.getAssignmentsForFace(f.id)
            if (assignments.none { it.id == r.assignmentId }) continue
            val changed = assignments.any { it.id > r.assignmentId && (it.path !in multiReanalysisPaths || it.personId != r.newPerson) }
            if (changed) continue
            n++
            if (n >= limit) break
        }
        return n
    }

    private val loggedSkippedUndo = HashSet<String>()

    /** Logs a skipped undo record only once while the app process runs. */
    private fun logSkippedUndo(sourceId: Long, op: MultiOp, detail: String, event: String = "empty") {
        val key = "$sourceId:${op.id}:${op.createdAt}:$event"
        synchronized(loggedSkippedUndo) {
            if (loggedSkippedUndo.add(key)) AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_UNDO_SKIPPED: person $sourceId op ${op.id}: $detail")
        }
    }

    suspend fun multiSplitUndoHistory(sourceId: Long): List<MultiUndoInfo> = mutex.withLock {
        loadMultiOps(sourceId).map {
            val restorable = countRestorable(it, 1)
            if (restorable == 0) logSkippedUndo(sourceId, it, "0 of ${it.faces.size} faces can be restored; skipped so earlier splits can be undone")
            MultiUndoInfo(it.id, it.kind, it.createdAt, it.faces.size, restorable)
        }
    }

    /** Undoes the newest operation of [sourceId] first. Restores faces, removes learned '아님' rows added by it, deletes created persons only if nothing else was added. */
    suspend fun undoMultiSplit(sourceId: Long, opId: Long): Int = withEditLock {
        val ops = loadMultiOps(sourceId)
        val op = ops.firstOrNull { it.id == opId } ?: return@withEditLock 0
        val newerEmpty = ArrayList<MultiOp>()
        for (newer in ops.takeWhile { it.id != op.id }) {
            if (countRestorable(newer, 1) == 0) {
                newerEmpty.add(newer)
            } else {
                AppLogger.w("FaceIndex", "FACE_MULTI_SPLIT_UNDO_ORDER: person $sourceId op $opId is not the newest undoable operation (${newer.id}); undo newer operations first")
                return@withEditLock -4
            }
        }
        for (newer in newerEmpty) {
            logSkippedUndo(sourceId, newer, "no restorable faces; skipping it to undo earlier op $opId")
        }
        if (backupBeforeFaceEdit("face_multi_split_undo") == null) return@withEditLock -2
        var restored = 0
        var skipped = 0
        var reanalysisIgnored = 0
        var rejectsRemoved = 0
        var personsDeleted = 0
        var personsKept = 0
        val uris = HashSet<String>()
        runInTransaction {
            for (r in op.faces) {
                val f = dao.getFace(r.faceId)
                val later = if (f == null) emptyList() else dao.getAssignmentsForFace(f.id).filter { it.id > r.assignmentId }
                val reanalysis = setOf("REINDEX_KEPT", "REINDEX_MOVE_DEFERRED", "REINDEX_UNALIGNED_KEPT", "CONFIRMED_KEPT", "ORPHAN_REUSED", "CONFIRMED_KEPT_UNMATCHED")
                val laterUserChange = later.any { it.path !in reanalysis || it.personId != r.newPerson }
                val originalThere = f != null && dao.getAssignmentsForFace(f.id).any { it.id == r.assignmentId }
                if (f == null || f.personId != r.newPerson || f.photoUri != r.photoUri || !originalThere || laterUserChange) {
                    skipped++
                    continue
                }
                dao.setFacePerson(f.id, r.prevPerson)
                val orphaned = if (later.isNotEmpty() && f.orphaned == 1) 1 else r.prevOrphaned
                dao.setConfirmedAndOrphaned(f.id, r.prevConfirmed, orphaned)
                for (a in later) dao.deleteAssignment(a.id)
                dao.deleteAssignment(r.assignmentId)
                if (later.isNotEmpty()) reanalysisIgnored += later.size
                if (r.rejectId > 0) {
                    dao.deleteRejects(listOf(r.rejectId))
                    rejectsRemoved++
                }
                uris.add(f.photoUri)
                restored++
            }
            for (p in op.persons) {
                if (!p.created) continue
                val person = dao.getPerson(p.personId) ?: continue
                val remaining = dao.getFacesForPerson(p.personId)
                if (remaining.isEmpty() && person.name.isNullOrBlank()) {
                    dao.deletePerson(p.personId)
                    sqlDb().execSQL("DELETE FROM multi_split_persons WHERE personId = ?", arrayOf<Any>(p.personId))
                    personsDeleted++
                } else if (remaining.isNotEmpty()) {
                    personsKept++
                    AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_UNDO_PERSON_KEPT: person ${p.personId} still has ${remaining.size} faces that were not part of this undo; not deleted")
                }
            }
            if (restored > 0) {
                refreshPhotos(uris)
                sqlDb().execSQL("UPDATE multi_split_ops SET undone = 1 WHERE id = ?", arrayOf<Any>(op.id))
                for (newer in newerEmpty) {
                    sqlDb().execSQL("UPDATE multi_split_ops SET undone = 2 WHERE id = ?", arrayOf<Any>(newer.id))
                    logSkippedUndo(sourceId, newer, "marked skipped (2), not undone; 0 faces restored from it", event = "marked")
                }
            }
        }
        clustering = null
        if (restored == 0) {
            AppLogger.w("FaceIndex", "FACE_MULTI_SPLIT_UNDO: person $sourceId op $opId (${op.kind}): restored=0, skippedChanged=$skipped, reanalysisRecordsIgnored=$reanalysisIgnored; undo record kept so it can be retried")
            return@withEditLock 0
        }
        AppLogger.i("FaceIndex", "FACE_MULTI_SPLIT_UNDO: person $sourceId op $opId (${op.kind}): restored=$restored, skippedChanged=$skipped, reanalysisRecordsIgnored=$reanalysisIgnored, learned '아님' removed=$rejectsRemoved, personsDeleted=$personsDeleted, personsKept=$personsKept")
        restored
    }

    /** Unnamed persons created as single-face groups by multi split and still holding one face. */
    suspend fun singletonSplitPersonIds(): Set<Long> = mutex.withLock {
        ensureMultiTables()
        val ids = HashSet<Long>()
        sqlDb().query("SELECT personId FROM multi_split_persons WHERE singleton = 1").use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
        ids.filter { id -> dao.getPerson(id)?.let { p -> p.name.isNullOrBlank() && p.unsorted == 0 } == true && dao.countFacesForPerson(id) == 1 }.toHashSet()
    }


    suspend fun personCoverFaces(): Map<Long, Long> = mutex.withLock {
        dao.getAllPersons().associate { p -> p.id to (dao.getFacesForPerson(p.id).minByOrNull { it.id }?.id ?: -1L) }.filterValues { it >= 0 }
    }

    /** Newest move operation of [sourceId] that has not been undone, for "비슷한 얼굴 다시 찾기". */
    suspend fun latestMultiSplitMoveOp(sourceId: Long): Long? = mutex.withLock {
        loadMultiOps(sourceId).firstOrNull { it.kind == "move" }?.id
    }

}
