package com.photosearch.faces

import android.content.Context
import android.graphics.Bitmap
import com.photosearch.data.FaceEntity
import com.photosearch.data.FaceRejectEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.AppLogger
import com.photosearch.utils.IndexPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-wide face index: detection/embedding (FaceEngine), incremental clustering (FaceClustering) and
 * all person edits (name, merge, remove/move a face). One Mutex serialises the worker and the People screen.
 *
 * Which faces count as "evidence" for matching (the in-memory cluster sums):
 *  - every face of a NAMED person, and every user-confirmed face (anchors: keep names through Index Now);
 *  - faces of unnamed clusters only if their photo is already at the current full re-index generation.
 * When no full re-index is pending that is simply every face. During Index Now it means unnamed clusters are
 * rebuilt from scratch with the current threshold, while named people keep attracting their faces.
 * v1.0.13: faces without eye landmarks (aligned = 0) never count as evidence and are kept in the "자동 분류 안 됨"
 * bucket; faces the user took out of a person are remembered (face_rejects) and keep similar faces out of it.
 */
class FaceIndex private constructor(private val context: Context) {

    companion object {
        @Volatile private var instance: FaceIndex? = null
        fun get(context: Context): FaceIndex =
            instance ?: synchronized(this) { instance ?: FaceIndex(context.applicationContext).also { instance = it } }
    }

    private val db by lazy { PhotoDatabase.getInstance(context) }
    private val dao get() = db.faceDao()
    val engine by lazy { FaceEngine(context) }
    private val mutex = Mutex()
    /** Background work (auto-merge after naming) that must outlive a screen. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var clustering: FaceClustering? = null
    private var cacheGen = -1
    private val inCache = HashSet<Long>()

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
        rows.filter { it.aligned == 1 && it.personId !in bucket && (it.personId in named || it.confirmed == 1 || it.photoGen >= gen) }
            .groupBy { it.personId }
            .forEach { (pid, rs) ->
                c.put(pid, pid in named, rs.map { FaceClustering.fromBytes(it.embedding) })
                rs.forEach { inCache.add(it.id) }
            }
        val rejects = dao.getAllRejects()
        rejects.groupBy { it.personId }.forEach { (pid, rs) -> c.setRejects(pid, rs.map { FaceClustering.fromBytes(it.embedding) }) }
        AppLogger.i("FaceIndex", "Loaded ${c.size} face clusters from ${inCache.size} of ${rows.size} faces (gen $gen; unnamed faces of photos not yet re-indexed are left out so they get re-clustered; ${rows.count { it.aligned == 0 }} faces without eye landmarks never count) and ${rejects.size} learned 'not this person' faces for ${rejects.map { it.personId }.distinct().size} people in ${System.currentTimeMillis() - t0} ms; FACE_CLUSTER_SIM=${FaceConfig.FACE_CLUSTER_SIM}, FACE_AUTO_ASSIGN_SIM=${FaceConfig.FACE_AUTO_ASSIGN_SIM}")
        clustering = c
        cacheGen = gen
        return c
    }

    /** Adds every face of [personId] that is not yet counted (a person just got a name -> all its faces become evidence). */
    private suspend fun includeAll(c: FaceClustering, personId: Long) {
        for (f in dao.getFacesForPerson(personId)) if (f.aligned == 1 && inCache.add(f.id)) c.add(personId, FaceClustering.fromBytes(f.embedding))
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

    /**
     * After the user merged two people: faces that are now this person's own cannot also be "not this person"
     * (e.g. a face moved from A to B, then A and B merged as the same person). Those learned faces are forgotten.
     */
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
        // Previous faces of this photo stay in the sums while the new faces are matched (if they count as evidence).
        val old = dao.getFacesForPhoto(uri)
        val now = System.currentTimeMillis()
        // User-confirmed faces are never moved by automatic steps: the same detection (identical box) in the same
        // photo keeps its person and its confirmed mark.
        val confirmedOld = old.filter { it.confirmed == 1 }.toMutableList()
        val otherOld = old.filter { it.confirmed == 0 }.toMutableList()
        var unsorted = 0; var changed = 0; var carried = 0
        for ((i, f) in detected.withIndex()) {
            val keep = confirmedOld.firstOrNull { sameBox(it, f) && dao.getPerson(it.personId) != null }
            if (keep != null) {
                confirmedOld.remove(keep)
                val newId = insertFace(uri, f, keep.personId, now, confirmed = 1)
                if (f.aligned && !isUnsorted(keep.personId)) { c.add(keep.personId, f.embedding); inCache.add(newId) }
                AppLogger.i("FaceIndex", "FACE_CONFIRMED_KEPT: face ${i + 1}/${detected.size} in $uri stays with person ${keep.personId} (user-confirmed, same detection; not re-matched)")
                continue
            }
            if (!f.aligned) {
                // Box crop only: the embedding is too unreliable to group automatically (user's choice, v1.0.13).
                val bucket = unsortedBucket()
                insertFace(uri, f, bucket, now)
                unsorted++
                AppLogger.d("FaceIndex", "FACE_UNSORTED: face ${i + 1}/${detected.size} in $uri has no eye landmarks -> '자동 분류 안 됨' (person $bucket), not matched")
                continue
            }
            // Same detection as stored, but a different embedding: the face pipeline changed (v1.0.13 alignment check).
            // The stored embeddings of other photos cannot be compared with the new one, so a named face keeps its name.
            val prev = otherOld.firstOrNull { sameBox(it, f) }
            if (prev != null) {
                otherOld.remove(prev)
                val sim = FaceClustering.cosine(FaceClustering.fromBytes(prev.embedding), f.embedding)
                if (sim < FaceConfig.FACE_SAME_EMBEDDING_SIM) {
                    changed++
                    val p = dao.getPerson(prev.personId)
                    if (p != null && p.name != null && p.unsorted == 0) {
                        carried++
                        val newId = insertFace(uri, f, p.id, now)
                        c.add(p.id, f.embedding); inCache.add(newId)
                        AppLogger.d("FaceIndex", "FACE_LABEL_CARRIED: face ${i + 1}/${detected.size} in $uri keeps person ${p.id} '${p.name}' (embedding changed since it was stored: cosine ${"%.3f".format(sim)} < ${FaceConfig.FACE_SAME_EMBEDDING_SIM}; use 정리 to check)")
                        continue
                    }
                }
            }
            val d = c.decide(f.embedding)
            if (d.rejectedClusterId != null) {
                val rp = dao.getPerson(d.rejectedClusterId)
                AppLogger.i("FaceIndex", "FACE_REJECT_BLOCK: face ${i + 1}/${detected.size} in $uri not given to person ${d.rejectedClusterId} '${rp?.name ?: ""}' (sim=${"%.3f".format(d.rejectedSim)}) because faces the user took out of that person are as close (${"%.3f".format(d.rejectSim)})")
            }
            val personId: Long = when (d.kind) {
                FaceClustering.Kind.AUTO_ASSIGN -> {
                    val name = dao.getPerson(d.clusterId!!)?.name
                    AppLogger.i("FaceIndex", "FACE_AUTO_ASSIGN: face ${i + 1}/${detected.size} in $uri -> person ${d.clusterId} '$name' sim=${"%.3f".format(d.bestSim)} (>= FACE_AUTO_ASSIGN_SIM ${d.threshold})")
                    d.clusterId!!
                }
                FaceClustering.Kind.JOIN -> {
                    AppLogger.d("FaceIndex", "FACE_CLUSTER_JOIN: face ${i + 1}/${detected.size} in $uri -> cluster ${d.clusterId} sim=${"%.3f".format(d.bestSim)} (>= FACE_CLUSTER_SIM ${d.threshold})")
                    d.clusterId!!
                }
                FaceClustering.Kind.NEW -> {
                    val id = dao.insertPerson(PersonEntity(createdAt = now))
                    val best = if (d.bestClusterId == null) "no clusters yet" else "best cluster ${d.bestClusterId} sim=${"%.3f".format(d.bestSim)} < ${d.threshold}"
                    AppLogger.d("FaceIndex", "FACE_CLUSTER_NEW: face ${i + 1}/${detected.size} in $uri -> new cluster $id ($best)")
                    id
                }
            }
            val newId = insertFace(uri, f, personId, now)
            c.add(personId, f.embedding)
            inCache.add(newId)
        }
        if (changed > 0) AppLogger.i("FaceIndex", "FACE_EMBEDDING_CHANGED: $changed faces in $uri got a different embedding than stored (face pipeline changed); $carried kept their named person, ${changed - carried} matched again")
        for (f in confirmedOld) AppLogger.w("FaceIndex", "FACE_CONFIRMED_LOST: user-confirmed face ${f.id} of person ${f.personId} in $uri was not detected again with the same box; its new detection (if any) was matched automatically")
        val touched = HashSet<Long>()
        for (f in old) { cacheSubtract(c, f); touched.add(f.personId) }
        if (old.isNotEmpty()) dao.deleteFaces(old.map { it.id })
        // clusters that lost their last face (unnamed only; named persons keep their name)
        for (pid in touched) deleteIfEmptyUnnamed(pid)
        if (detected.isNotEmpty() || old.isNotEmpty()) {
            AppLogger.d("FaceIndex", "FACES: $uri -> ${detected.size} faces (${detected.count { !it.aligned }} without landmarks, $unsorted to '자동 분류 안 됨', ${detected.count { it.labelsSwapped }} with ML Kit left/right swapped), replaced ${old.size} (${old.count { it.confirmed == 1 }} were user-confirmed)")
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

    /**
     * Names a person. If another person already has this name, the two are merged (same person, e.g. a
     * child at different ages). Blank name clears it. Returns the id that now holds the name.
     * After a name is saved, unnamed clusters that match it are pulled in in the background (PERSON_AUTO_MERGE).
     */
    suspend fun rename(personId: Long, rawName: String): Long {
        val result = mutex.withLock {
            val c = clusters()
            if (isUnsorted(personId)) {
                AppLogger.w("FaceIndex", "PERSON_NAME_REFUSED: person $personId is the '자동 분류 안 됨' bucket; move its faces to a person instead")
                return personId
            }
            val name = rawName.trim().ifEmpty { null }
            val existing = if (name == null) null else dao.getAllPersons().firstOrNull { it.id != personId && it.unsorted == 0 && it.name.equals(name, ignoreCase = true) }
            val uris = dao.getPhotoUrisForPerson(personId)
            if (existing != null) {
                dao.moveFaces(personId, existing.id)
                dao.moveRejects(personId, existing.id)
                dao.deletePerson(personId)
                c.merge(personId, existing.id)
                c.setNamed(existing.id, true)
                includeAll(c, existing.id)
                forgetOwnFaces(c, existing.id)
                AppLogger.i("FaceIndex", "PERSON_MERGE: person $personId named '$name' merged into existing person ${existing.id} with the same name (${uris.size} photos)")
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
        if (rawName.isNotBlank()) autoMergeInBackground(result)
        return result
    }

    /** Merges [fromId] into [intoId]; into keeps its name (or takes from's name if it had none). */
    suspend fun merge(fromId: Long, intoId: Long, autoMergeAfter: Boolean = false) {
        mutex.withLock { mergeLocked(fromId, intoId, "PERSON_MERGE") }
        if (autoMergeAfter) autoMergeInBackground(intoId)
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
        val uris = dao.getPhotoUrisForPerson(fromId)
        dao.moveFaces(fromId, intoId)
        dao.moveRejects(fromId, intoId)
        dao.deletePerson(fromId)
        c.merge(fromId, intoId)
        if (into.name == null && from?.name != null) dao.setPersonName(intoId, from.name)
        val named = (into.name ?: from?.name) != null
        c.setNamed(intoId, named)
        if (named) includeAll(c, intoId)
        forgetOwnFaces(c, intoId)
        AppLogger.i("FaceIndex", "$tag: person $fromId '${from?.name ?: ""}' merged into $intoId '${into.name ?: from?.name ?: ""}' (${uris.size} photos)")
        refreshPhotos(uris + dao.getPhotoUrisForPerson(intoId))
    }

    private fun autoMergeInBackground(personId: Long) {
        scope.launch {
            try { autoMergeInto(personId) } catch (e: Exception) { AppLogger.e("FaceIndex", "PERSON_AUTO_MERGE failed for person $personId", e) }
        }
    }

    /**
     * After a name is saved: every unnamed cluster whose mean is at least FACE_AUTO_ASSIGN_SIM (approved 0.60)
     * similar to the named person's mean is merged into it. User-confirmed faces in such a cluster stay where
     * they are. Returns the number of clusters merged.
     */
    suspend fun autoMergeInto(personId: Long): Int = mutex.withLock {
        val person = dao.getPerson(personId) ?: return@withLock 0
        val name = person.name ?: return@withLock 0
        val c = clusters()
        val t0 = System.currentTimeMillis()
        if (person.unsorted == 1) return@withLock 0
        val unnamed = dao.getAllPersons().filter { it.name == null && it.unsorted == 0 }.map { it.id }.toHashSet()
        val rows = dao.getAllFaceEmbeddings().filter { it.aligned == 1 }
        val target = FloatArray(128)
        rows.filter { it.personId == personId }.forEach { r -> FaceClustering.fromBytes(r.embedding).forEachIndexed { i, v -> target[i] += v } }
        val learned = FaceClustering.RejectModel.of(dao.getRejectsForPerson(personId).map { FaceClustering.fromBytes(it.embedding) })
        var merged = 0; var movedFaces = 0; var tested = 0; var blockedFaces = 0
        val byCluster = rows.filter { it.personId in unnamed }.groupBy { it.personId }
        for ((cid, rs) in byCluster) {
            tested++
            val sum = FloatArray(128)
            rs.forEach { r -> FaceClustering.fromBytes(r.embedding).forEachIndexed { i, v -> sum[i] += v } }
            val sim = FaceClustering.cosine(sum, target)
            if (sim < FaceConfig.FACE_AUTO_ASSIGN_SIM) continue
            val movable = rs.filter { it.confirmed == 0 }
            if (movable.isEmpty()) continue
            val uris = HashSet<String>()
            var blocked = 0
            for (r in movable) {
                if (learned.size > 0) {
                    val e = FaceClustering.fromBytes(r.embedding)
                    val ps = FaceClustering.cosine(e, target)
                    if (learned.blocks(e, ps)) {
                        blocked++
                        AppLogger.d("FaceIndex", "PERSON_AUTO_MERGE_REJECT_SKIP: face ${r.id} of cluster $cid stays: as close to faces taken out of '$name' (${"%.3f".format(learned.sim(e))}) as to '$name' (${"%.3f".format(ps)})")
                        continue
                    }
                }
                val f = dao.getFace(r.id) ?: continue
                cacheSubtract(c, f)
                dao.setFacePerson(r.id, personId)
                if (inCache.add(r.id)) c.add(personId, FaceClustering.fromBytes(r.embedding))
                uris.add(f.photoUri)
            }
            blockedFaces += blocked
            if (uris.isEmpty() && blocked > 0) {
                AppLogger.i("FaceIndex", "PERSON_AUTO_MERGE_REJECT_SKIP: unnamed cluster $cid sim=${"%.3f".format(sim)} not merged into '$name': all $blocked movable faces look like faces the user took out of '$name'")
                continue
            }
            AppLogger.i("FaceIndex", "PERSON_AUTO_MERGE: unnamed cluster $cid (${movable.size - blocked} faces${if (movable.size < rs.size) ", ${rs.size - movable.size} user-confirmed kept" else ""}${if (blocked > 0) ", $blocked kept out: like faces taken out of this person (PERSON_AUTO_MERGE_REJECT_SKIP)" else ""}) -> person $personId '$name' sim=${"%.3f".format(sim)} (>= FACE_AUTO_ASSIGN_SIM ${FaceConfig.FACE_AUTO_ASSIGN_SIM})")
            deleteIfEmptyUnnamed(cid)
            refreshPhotos(uris)
            merged++; movedFaces += movable.size - blocked
        }
        AppLogger.i("FaceIndex", "PERSON_AUTO_MERGE_SUMMARY: person $personId '$name': tested $tested unnamed clusters, merged $merged ($movedFaces faces, $blockedFaces kept out by what was learned) in ${System.currentTimeMillis() - t0} ms")
        merged
    }

    /** One face (and the faces that look more like the target) to move. */
    data class MovePlan(val pickedFaceId: Long, val sourceId: Long, val targetId: Long, val moves: List<Move>) {
        val photoCount: Int get() = moves.map { it.photoUri }.distinct().size
    }
    data class Move(val faceId: Long, val photoUri: String, val simSource: Float, val simTarget: Float, val picked: Boolean)

    /**
     * Preview for "move this face to <target>": every other face of the source person moves too if it is closer
     * to the target mean (target faces + the picked face) than to the source mean (source faces without the
     * picked face) AND its similarity to the target is at least FACE_AUTO_ASSIGN_SIM (approved 0.60, v1.0.11; skipped
     * candidates are logged FACE_REASSIGN_SKIP). User-confirmed faces never move along. Nothing is changed here.
     */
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
        source.filter { it.id != faceId && it.aligned == 1 }.forEach { f -> FaceClustering.fromBytes(f.embedding).forEachIndexed { i, v -> srcSum[i] += v } }
        val tgtSum = if (picked.aligned == 1) pickedE.copyOf() else FloatArray(pickedE.size)
        dao.getFacesForPerson(targetId).filter { it.aligned == 1 }.forEach { f -> FaceClustering.fromBytes(f.embedding).forEachIndexed { i, v -> tgtSum[i] += v } }
        val learned = FaceClustering.RejectModel.of(dao.getRejectsForPerson(targetId).map { FaceClustering.fromBytes(it.embedding) })
        val moves = ArrayList<Move>()
        moves.add(Move(faceId, picked.photoUri, FaceClustering.cosine(pickedE, srcSum), FaceClustering.cosine(pickedE, tgtSum), true))
        val targetCount = dao.countFacesForPerson(targetId)
        var confirmedKept = 0; var closerToSource = 0; var belowGate = 0; var learnedSkip = 0; var unaligned = 0
        // Faces in the '자동 분류 안 됨' bucket, and faces without eye landmarks, never move along (unreliable).
        for (f in if (fromBucket || picked.aligned == 0) emptyList() else source) {
            if (f.id == faceId) continue
            if (f.confirmed == 1) { confirmedKept++; continue }
            if (f.aligned == 0) { unaligned++; continue }
            val e = FaceClustering.fromBytes(f.embedding)
            val s = FaceClustering.cosine(e, srcSum)
            val t = FaceClustering.cosine(e, tgtSum)
            if (t <= s) {
                closerToSource++
                AppLogger.d("FaceIndex", "FACE_REASSIGN_KEEP: face ${f.id} closer to source: sim_source=${"%.3f".format(s)} >= sim_target=${"%.3f".format(t)}")
                continue
            }
            if (t < FaceConfig.FACE_AUTO_ASSIGN_SIM) {
                belowGate++
                AppLogger.i("FaceIndex", "FACE_REASSIGN_SKIP: face ${f.id} closer to target $targetId but sim_target=${"%.3f".format(t)} < FACE_AUTO_ASSIGN_SIM ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (sim_source=${"%.3f".format(s)}); stays in person $sourceId")
                continue
            }
            if (learned.blocks(e, t)) {
                learnedSkip++
                AppLogger.i("FaceIndex", "FACE_REASSIGN_REJECT_SKIP: face ${f.id} closer to target $targetId (sim_target=${"%.3f".format(t)}) but as close to faces the user took out of the target (${"%.3f".format(learned.sim(e))}); stays in person $sourceId")
                continue
            }
            moves.add(Move(f.id, f.photoUri, s, t, false))
        }
        AppLogger.i("FaceIndex", "FACE_REASSIGN_PLAN: picked face $faceId, source $sourceId has ${source.size} faces, target $targetId has $targetCount faces (+ picked); " +
            "picked sim_source=${"%.3f".format(moves[0].simSource)} sim_target=${"%.3f".format(moves[0].simTarget)}; others: ${moves.size - 1} move along, " +
            "$closerToSource closer to source (FACE_REASSIGN_KEEP, debug), $belowGate below ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (FACE_REASSIGN_SKIP), $learnedSkip like faces taken out of the target (FACE_REASSIGN_REJECT_SKIP), $confirmedKept user-confirmed, $unaligned without eye landmarks${if (fromBucket) "; source is the '자동 분류 안 됨' bucket: nothing moves along" else ""}")
        MovePlan(faceId, sourceId, targetId, moves)
    }

    /**
     * Applies a [planMove] result. The picked face becomes user-confirmed. Learned (v1.0.13): the faces that moved
     * are "not the source person", the faces the user left out of the preview are "not the target person"; a face
     * moved onto a person that had it as "not this person" is forgotten there (the user changed their mind).
     */
    suspend fun applyMove(plan: MovePlan, excluded: Set<Long> = emptySet()) = mutex.withLock {
        val c = clusters()
        val target = dao.getPerson(plan.targetId) ?: return@withLock
        val source = dao.getPerson(plan.sourceId)
        val learnSource = source != null && source.unsorted == 0
        val now = System.currentTimeMillis()
        var learned = 0; var forgotten = 0
        // Faces the user took out of the preview stay where they are and become user-confirmed there.
        for (m in plan.moves) if (!m.picked && m.faceId in excluded) {
            val f = dao.getFace(m.faceId) ?: continue
            if (f.personId != plan.sourceId) continue
            dao.setConfirmed(f.id)
            if (f.aligned == 1 && inCache.add(f.id)) c.add(f.personId, FaceClustering.fromBytes(f.embedding))
            if (learnReject(c, plan.targetId, f, now)) learned++
            AppLogger.i("FaceIndex", "FACE_REASSIGN_EXCLUDED: face ${f.id} excluded by user from the move preview; stays in person ${plan.sourceId} '${source?.name ?: ""}' (now user-confirmed; learned: not ${plan.targetId} '${target.name ?: ""}') sim_source=${"%.3f".format(m.simSource)} sim_target=${"%.3f".format(m.simTarget)}")
        }
        val moving = plan.moves.filter { it.picked || it.faceId !in excluded }
        for (m in moving) {
            val f = dao.getFace(m.faceId) ?: continue
            if (f.personId != plan.sourceId) continue
            val wasCounted = inCache.contains(f.id)
            cacheSubtract(c, f)
            dao.setFacePerson(f.id, plan.targetId)
            if (m.picked) dao.setConfirmed(f.id)
            if (f.aligned == 1 && (wasCounted || target.name != null || m.picked)) { inCache.add(f.id); c.add(plan.targetId, FaceClustering.fromBytes(f.embedding)) }
            if (learnSource && learnReject(c, plan.sourceId, f, now)) learned++
            forgotten += forgetReject(plan.targetId, f)
            AppLogger.i("FaceIndex", "FACE_REASSIGN: face ${f.id} ${if (m.picked) "(picked by user, now confirmed)" else "(closer to target)"} person ${plan.sourceId} '${source?.name ?: ""}' -> ${plan.targetId} '${target.name ?: ""}' sim_source=${"%.3f".format(m.simSource)} sim_target=${"%.3f".format(m.simTarget)}")
        }
        if (forgotten > 0) reloadRejects(c, plan.targetId)
        AppLogger.i("FaceIndex", "FACE_REASSIGN_SUMMARY: ${moving.size} faces in ${moving.map { it.photoUri }.distinct().size} photos (${plan.moves.size - moving.size} excluded by user) moved from person ${plan.sourceId} '${source?.name ?: ""}' to ${plan.targetId} '${target.name ?: ""}'")
        if (learned > 0 || forgotten > 0) AppLogger.i("FaceIndex", "FACE_REJECT_LEARNED: +$learned from this move, $forgotten forgotten (moved back by the user); ${learnedNote(c, plan.sourceId)}; ${learnedNote(c, plan.targetId)}")
        deleteIfEmptyUnnamed(plan.sourceId)
        refreshPhotos(moving.map { it.photoUri })
    }

    /**
     * What "빼기" or "정리" would take out of one person. [pickedFaceId] is the face the user tapped (빼기); null for
     * 정리 (every face listed was found by the app).
     */
    data class RemovePlan(val personId: Long, val pickedFaceId: Long?, val removes: List<Removal>, val learnedBefore: Int) {
        val photoCount: Int get() = removes.map { it.photoUri }.distinct().size
        val isCleanup: Boolean get() = pickedFaceId == null
    }
    /** [simPerson]: similarity to the rest of the person; [simRemoved]: to the faces taken out of it (NaN if none). */
    data class Removal(val faceId: Long, val photoUri: String, val simPerson: Float, val simRemoved: Float, val picked: Boolean)

    private fun sumOf(vs: List<FloatArray>, dim: Int = 128): FloatArray {
        val s = FloatArray(vs.firstOrNull()?.size ?: dim)
        vs.forEach { v -> for (i in s.indices) s[i] += v[i] }
        return s
    }

    private fun minus(sum: FloatArray, e: FloatArray) = FloatArray(sum.size) { sum[it] - e[it] }

    /**
     * Preview for "빼기" on one face: the face itself, plus every other face of the same person that the learned rule
     * already puts on the removed side, i.e. it is more similar to the faces taken out of this person (earlier ones +
     * this one, grouped by FACE_CLUSTER_SIM) than to the rest of the person (leave-one-out mean), and at least
     * FACE_AUTO_ASSIGN_SIM similar to them. User-confirmed faces and faces without eye landmarks never come along.
     * Nothing is changed here.
     */
    suspend fun planRemove(faceId: Long): RemovePlan? = mutex.withLock {
        val picked = dao.getFace(faceId) ?: return@withLock null
        val person = dao.getPerson(picked.personId) ?: return@withLock null
        if (person.unsorted == 1) return@withLock null
        val faces = dao.getFacesForPerson(person.id)
        val earlier = dao.getRejectsForPerson(person.id).map { FaceClustering.fromBytes(it.embedding) }
        val pickedE = FaceClustering.fromBytes(picked.embedding)
        val rest = sumOf(faces.filter { it.id != faceId && it.aligned == 1 }.map { FaceClustering.fromBytes(it.embedding) })
        val removes = arrayListOf(Removal(faceId, picked.photoUri, FaceClustering.cosine(pickedE, rest), Float.NaN, true))
        var closer = 0; var belowGate = 0; var confirmed = 0; var unaligned = 0
        if (picked.aligned == 1) {
            val learned = FaceClustering.RejectModel.of(earlier + listOf(pickedE))
            for (g in faces) {
                if (g.id == faceId) continue
                if (g.confirmed == 1) { confirmed++; continue }
                if (g.aligned == 0) { unaligned++; continue }
                val e = FaceClustering.fromBytes(g.embedding)
                val s = FaceClustering.cosine(e, minus(rest, e))
                val r = learned.sim(e)
                if (r <= s) { closer++; continue }
                if (r < FaceConfig.FACE_AUTO_ASSIGN_SIM) {
                    belowGate++
                    AppLogger.d("FaceIndex", "FACE_REMOVE_SKIP: face ${g.id} more like the removed faces (${"%.3f".format(r)}) than like person ${person.id} (${"%.3f".format(s)}) but below FACE_AUTO_ASSIGN_SIM ${FaceConfig.FACE_AUTO_ASSIGN_SIM}; stays")
                    continue
                }
                removes.add(Removal(g.id, g.photoUri, s, r, false))
            }
        }
        AppLogger.i("FaceIndex", "FACE_REMOVE_PLAN: picked face $faceId of person ${person.id} '${person.name ?: ""}' (${faces.size} faces, ${earlier.size} taken out before); ${removes.size - 1} look-alikes proposed to go with it, $closer closer to the person, $belowGate below ${FaceConfig.FACE_AUTO_ASSIGN_SIM}, $confirmed user-confirmed, $unaligned without eye landmarks${if (picked.aligned == 0) "; picked face has no eye landmarks: only it is taken out, nothing is learned" else ""}")
        RemovePlan(person.id, faceId, removes, earlier.size)
    }

    /**
     * Preview for "정리" (check one person): the faces that do not fit the person. The person's centre is found
     * robustly (FaceClustering.robustCenter: the biggest group of faces that look alike), so wrong faces do not
     * drag it. A face is proposed when it is less than
     * FACE_AUTO_ASSIGN_SIM similar to that centre (it would not be given to this person today), or when it is at
     * least as similar to faces already taken out of the person. User-confirmed faces and faces without eye
     * landmarks are never proposed. Worst first. Nothing is changed here.
     */
    suspend fun planCleanup(personId: Long): RemovePlan? = mutex.withLock {
        val person = dao.getPerson(personId) ?: return@withLock null
        if (person.unsorted == 1) return@withLock null
        val t0 = System.currentTimeMillis()
        val faces = dao.getFacesForPerson(personId).filter { it.aligned == 1 }
        val es = faces.map { FaceClustering.fromBytes(it.embedding) }
        val center = FaceClustering.robustCenter(es, FaceConfig.FACE_AUTO_ASSIGN_SIM)
        if (es.size > FaceConfig.FACE_CLEANUP_SAMPLE) AppLogger.i("FaceIndex", "FACE_CLEANUP_SAMPLED: person $personId has ${es.size} faces; the centre start was searched among ${FaceConfig.FACE_CLEANUP_SAMPLE} evenly spaced faces (FACE_CLEANUP_SAMPLE, speed); all ${es.size} faces are still checked")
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
        AppLogger.i("FaceIndex", "FACE_CLEANUP_PLAN: person $personId '${person.name ?: ""}': ${faces.size} faces with eye landmarks, centre from ${center.how} (${center.members} faces); proposed ${removes.size}: $low below FACE_AUTO_ASSIGN_SIM ${FaceConfig.FACE_AUTO_ASSIGN_SIM}, $likeRemoved like faces taken out before (${earlier.size}); ${System.currentTimeMillis() - t0} ms")
        RemovePlan(personId, null, removes, earlier.size)
    }

    /**
     * Applies [planRemove] / [planCleanup]. Faces in [kept] stay and become user-confirmed. Every face that goes is
     * learned as "not this person" (FACE_REJECT_LEARNED), so automatic steps will not put it or look-alikes back.
     * 빼기: the faces go together into one new unnamed person; the picked face is user-confirmed.
     * 정리: each face is matched again (this person excluded by what was just learned): it joins the most similar
     * other person or cluster, or starts a new one.
     */
    suspend fun applyRemove(plan: RemovePlan, kept: Set<Long> = emptySet()) = mutex.withLock {
        val c = clusters()
        val person = dao.getPerson(plan.personId) ?: return@withLock
        if (person.unsorted == 1) return@withLock
        val now = System.currentTimeMillis()
        for (r in plan.removes) if (!r.picked && r.faceId in kept) {
            val f = dao.getFace(r.faceId) ?: continue
            if (f.personId != plan.personId) continue
            dao.setConfirmed(f.id)
            if (f.aligned == 1 && inCache.add(f.id)) c.add(f.personId, FaceClustering.fromBytes(f.embedding))
            AppLogger.i("FaceIndex", "FACE_REMOVE_KEPT: face ${f.id} kept by the user in person ${plan.personId} '${person.name ?: ""}' (now user-confirmed) sim_person=${"%.3f".format(r.simPerson)}")
        }
        val going = plan.removes.filter { it.picked || it.faceId !in kept }
            .mapNotNull { r -> dao.getFace(r.faceId)?.takeIf { it.personId == plan.personId }?.let { r to it } }
        // Learn first, so that matching the faces again below cannot put them back.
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
                uris.add(f.photoUri)
                AppLogger.i("FaceIndex", "FACE_REMOVED: face ${f.id} ${if (r.picked) "(picked by user, now confirmed)" else "(look-alike)"} out of person ${plan.personId} '${person.name ?: ""}' into new cluster $newId sim_person=${"%.3f".format(r.simPerson)}${if (r.simRemoved.isNaN()) "" else " sim_removed=${"%.3f".format(r.simRemoved)}"}")
            }
        } else {
            var newClusters = 0
            for ((r, f) in going) {
                val e = FaceClustering.fromBytes(f.embedding)
                val d = c.decide(e)
                val to = d.clusterId ?: dao.insertPerson(PersonEntity(createdAt = now)).also { newClusters++ }
                dao.setFacePerson(f.id, to)
                c.add(to, e); inCache.add(f.id)
                uris.add(f.photoUri)
                AppLogger.i("FaceIndex", "FACE_CLEANUP_MOVED: face ${f.id} out of person ${plan.personId} '${person.name ?: ""}' (sim_person=${"%.3f".format(r.simPerson)}) -> ${d.kind} person $to${if (d.clusterId != null) " sim=${"%.3f".format(d.bestSim)}" else ""}")
            }
            if (going.isNotEmpty()) AppLogger.i("FaceIndex", "FACE_CLEANUP_SUMMARY: ${going.size} faces out of person ${plan.personId} '${person.name ?: ""}' ($newClusters new clusters), ${plan.removes.size - going.size} kept by the user")
        }
        AppLogger.i("FaceIndex", "FACE_REJECT_LEARNED: +$learned from ${if (plan.isCleanup) "정리" else "빼기"}; ${learnedNote(c, plan.personId)} (${going.size} faces in ${uris.size} photos taken out)")
        deleteIfEmptyUnnamed(plan.personId)
        refreshPhotos(uris)
    }

    /** "Not this person" on one face only (no look-alikes): same as 빼기 with every look-alike kept out of the plan. */
    suspend fun removeFace(faceId: Long) {
        val plan = planRemove(faceId) ?: return
        applyRemove(plan.copy(removes = plan.removes.filter { it.picked }))
    }

    /** Forgets everything learned for one person (the user's reset). */
    suspend fun forgetLearned(personId: Long) = mutex.withLock {
        val c = clusters()
        val n = dao.deleteRejectsForPerson(personId)
        c.setRejects(personId, emptyList())
        AppLogger.i("FaceIndex", "FACE_REJECT_CLEARED: person $personId: $n learned faces forgotten by the user")
        n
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
        for (u in uris) {
            val fs = dao.getFacesForPhoto(u)
            for (f in fs) { cacheSubtract(c, f); touched.add(f.personId) }
            if (fs.isNotEmpty()) { dao.deleteFacesForPhoto(u); n += fs.size }
        }
        for (pid in touched) deleteIfEmptyUnnamed(pid)
        if (n > 0) AppLogger.i("FaceIndex", "FACES_PHOTO_DELETED: $n faces of ${uris.size} deleted photos removed")
    }
}
