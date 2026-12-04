package com.photosearch.faces

import android.content.Context
import android.graphics.Bitmap
import com.photosearch.data.FaceEntity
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
        val named = dao.getAllPersons().filter { it.name != null }.map { it.id }.toHashSet()
        val rows = dao.getAllFaceEmbeddings()
        rows.filter { it.personId in named || it.confirmed == 1 || it.photoGen >= gen }
            .groupBy { it.personId }
            .forEach { (pid, rs) ->
                c.put(pid, pid in named, rs.map { FaceClustering.fromBytes(it.embedding) })
                rs.forEach { inCache.add(it.id) }
            }
        AppLogger.i("FaceIndex", "Loaded ${c.size} face clusters from ${inCache.size} of ${rows.size} faces (gen $gen; unnamed faces of photos not yet re-indexed are left out so they get re-clustered) in ${System.currentTimeMillis() - t0} ms; FACE_CLUSTER_SIM=${FaceConfig.FACE_CLUSTER_SIM}, FACE_AUTO_ASSIGN_SIM=${FaceConfig.FACE_AUTO_ASSIGN_SIM}")
        clustering = c
        cacheGen = gen
        return c
    }

    /** Adds every face of [personId] that is not yet counted (a person just got a name -> all its faces become evidence). */
    private suspend fun includeAll(c: FaceClustering, personId: Long) {
        for (f in dao.getFacesForPerson(personId)) if (inCache.add(f.id)) c.add(personId, FaceClustering.fromBytes(f.embedding))
    }

    private fun cacheSubtract(c: FaceClustering, f: FaceEntity) {
        if (inCache.remove(f.id)) c.subtract(f.personId, FaceClustering.fromBytes(f.embedding))
    }

    private suspend fun deleteIfEmptyUnnamed(personId: Long) {
        val p = dao.getPerson(personId) ?: return
        if (p.name == null && dao.countFacesForPerson(personId) == 0) dao.deletePerson(personId)
    }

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
        for ((i, f) in detected.withIndex()) {
            val keep = confirmedOld.firstOrNull { it.boxLeft == f.left && it.boxTop == f.top && it.boxRight == f.right && it.boxBottom == f.bottom && dao.getPerson(it.personId) != null }
            if (keep != null) {
                confirmedOld.remove(keep)
                val newId = dao.insertFace(FaceEntity(photoUri = uri, boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom,
                    embedding = FaceClustering.toBytes(f.embedding), personId = keep.personId, createdAt = now, confirmed = 1))
                c.add(keep.personId, f.embedding); inCache.add(newId)
                AppLogger.i("FaceIndex", "FACE_CONFIRMED_KEPT: face ${i + 1}/${detected.size} in $uri stays with person ${keep.personId} (user-confirmed, same detection; not re-matched)")
                continue
            }
            val d = c.decide(f.embedding)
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
            val newId = dao.insertFace(FaceEntity(photoUri = uri, boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom,
                embedding = FaceClustering.toBytes(f.embedding), personId = personId, createdAt = now))
            c.add(personId, f.embedding)
            inCache.add(newId)
        }
        for (f in confirmedOld) AppLogger.w("FaceIndex", "FACE_CONFIRMED_LOST: user-confirmed face ${f.id} of person ${f.personId} in $uri was not detected again with the same box; its new detection (if any) was matched automatically")
        val touched = HashSet<Long>()
        for (f in old) { cacheSubtract(c, f); touched.add(f.personId) }
        if (old.isNotEmpty()) dao.deleteFaces(old.map { it.id })
        // clusters that lost their last face (unnamed only; named persons keep their name)
        for (pid in touched) deleteIfEmptyUnnamed(pid)
        if (detected.isNotEmpty() || old.isNotEmpty()) {
            AppLogger.d("FaceIndex", "FACES: $uri -> ${detected.size} faces (${detected.count { !it.aligned }} without landmarks), replaced ${old.size} (${old.count { it.confirmed == 1 }} were user-confirmed)")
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
            val name = rawName.trim().ifEmpty { null }
            val existing = if (name == null) null else dao.getAllPersons().firstOrNull { it.id != personId && it.name.equals(name, ignoreCase = true) }
            val uris = dao.getPhotoUrisForPerson(personId)
            if (existing != null) {
                dao.moveFaces(personId, existing.id)
                dao.deletePerson(personId)
                c.merge(personId, existing.id)
                c.setNamed(existing.id, true)
                includeAll(c, existing.id)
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
        val uris = dao.getPhotoUrisForPerson(fromId)
        dao.moveFaces(fromId, intoId)
        dao.deletePerson(fromId)
        c.merge(fromId, intoId)
        if (into.name == null && from?.name != null) dao.setPersonName(intoId, from.name)
        val named = (into.name ?: from?.name) != null
        c.setNamed(intoId, named)
        if (named) includeAll(c, intoId)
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
        val unnamed = dao.getAllPersons().filter { it.name == null }.map { it.id }.toHashSet()
        val rows = dao.getAllFaceEmbeddings()
        val target = FloatArray(128)
        rows.filter { it.personId == personId }.forEach { r -> FaceClustering.fromBytes(r.embedding).forEachIndexed { i, v -> target[i] += v } }
        var merged = 0; var movedFaces = 0; var tested = 0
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
            for (r in movable) {
                val f = dao.getFace(r.id) ?: continue
                cacheSubtract(c, f)
                dao.setFacePerson(r.id, personId)
                if (inCache.add(r.id)) c.add(personId, FaceClustering.fromBytes(r.embedding))
                uris.add(f.photoUri)
            }
            AppLogger.i("FaceIndex", "PERSON_AUTO_MERGE: unnamed cluster $cid (${movable.size} faces${if (movable.size < rs.size) ", ${rs.size - movable.size} user-confirmed kept" else ""}) -> person $personId '$name' sim=${"%.3f".format(sim)} (>= FACE_AUTO_ASSIGN_SIM ${FaceConfig.FACE_AUTO_ASSIGN_SIM})")
            deleteIfEmptyUnnamed(cid)
            refreshPhotos(uris)
            merged++; movedFaces += movable.size
        }
        AppLogger.i("FaceIndex", "PERSON_AUTO_MERGE_SUMMARY: person $personId '$name': tested $tested unnamed clusters, merged $merged ($movedFaces faces) in ${System.currentTimeMillis() - t0} ms")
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
        val pickedE = FaceClustering.fromBytes(picked.embedding)
        val source = dao.getFacesForPerson(sourceId)
        val srcSum = FloatArray(pickedE.size)
        source.filter { it.id != faceId }.forEach { f -> FaceClustering.fromBytes(f.embedding).forEachIndexed { i, v -> srcSum[i] += v } }
        val tgtSum = pickedE.copyOf()
        dao.getFacesForPerson(targetId).forEach { f -> FaceClustering.fromBytes(f.embedding).forEachIndexed { i, v -> tgtSum[i] += v } }
        val moves = ArrayList<Move>()
        moves.add(Move(faceId, picked.photoUri, FaceClustering.cosine(pickedE, srcSum), FaceClustering.cosine(pickedE, tgtSum), true))
        val targetCount = dao.countFacesForPerson(targetId)
        var confirmedKept = 0; var closerToSource = 0; var belowGate = 0
        for (f in source) {
            if (f.id == faceId) continue
            if (f.confirmed == 1) { confirmedKept++; continue }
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
            moves.add(Move(f.id, f.photoUri, s, t, false))
        }
        AppLogger.i("FaceIndex", "FACE_REASSIGN_PLAN: picked face $faceId, source $sourceId has ${source.size} faces, target $targetId has $targetCount faces (+ picked); " +
            "picked sim_source=${"%.3f".format(moves[0].simSource)} sim_target=${"%.3f".format(moves[0].simTarget)}; others: ${moves.size - 1} move along, " +
            "$closerToSource closer to source (FACE_REASSIGN_KEEP, debug), $belowGate below ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (FACE_REASSIGN_SKIP), $confirmedKept user-confirmed")
        MovePlan(faceId, sourceId, targetId, moves)
    }

    /** Applies a [planMove] result. The picked face becomes user-confirmed. */
    suspend fun applyMove(plan: MovePlan, excluded: Set<Long> = emptySet()) = mutex.withLock {
        val c = clusters()
        val target = dao.getPerson(plan.targetId) ?: return@withLock
        val source = dao.getPerson(plan.sourceId)
        // Faces the user took out of the preview stay where they are and become user-confirmed there.
        for (m in plan.moves) if (!m.picked && m.faceId in excluded) {
            val f = dao.getFace(m.faceId) ?: continue
            if (f.personId != plan.sourceId) continue
            dao.setConfirmed(f.id)
            if (inCache.add(f.id)) c.add(f.personId, FaceClustering.fromBytes(f.embedding))
            AppLogger.i("FaceIndex", "FACE_REASSIGN_EXCLUDED: face ${f.id} excluded by user from the move preview; stays in person ${plan.sourceId} '${source?.name ?: ""}' (now user-confirmed) sim_source=${"%.3f".format(m.simSource)} sim_target=${"%.3f".format(m.simTarget)}")
        }
        val moving = plan.moves.filter { it.picked || it.faceId !in excluded }
        for (m in moving) {
            val f = dao.getFace(m.faceId) ?: continue
            if (f.personId != plan.sourceId) continue
            val wasCounted = inCache.contains(f.id)
            cacheSubtract(c, f)
            dao.setFacePerson(f.id, plan.targetId)
            if (m.picked) dao.setConfirmed(f.id)
            if (wasCounted || target.name != null || m.picked) { inCache.add(f.id); c.add(plan.targetId, FaceClustering.fromBytes(f.embedding)) }
            AppLogger.i("FaceIndex", "FACE_REASSIGN: face ${f.id} ${if (m.picked) "(picked by user, now confirmed)" else "(closer to target)"} person ${plan.sourceId} '${source?.name ?: ""}' -> ${plan.targetId} '${target.name ?: ""}' sim_source=${"%.3f".format(m.simSource)} sim_target=${"%.3f".format(m.simTarget)}")
        }
        AppLogger.i("FaceIndex", "FACE_REASSIGN_SUMMARY: ${moving.size} faces in ${moving.map { it.photoUri }.distinct().size} photos (${plan.moves.size - moving.size} excluded by user) moved from person ${plan.sourceId} '${source?.name ?: ""}' to ${plan.targetId} '${target.name ?: ""}'")
        deleteIfEmptyUnnamed(plan.sourceId)
        refreshPhotos(moving.map { it.photoUri })
    }

    /** "Not this person": moves one face out into its own new unnamed cluster (user-confirmed). */
    suspend fun removeFace(faceId: Long) = mutex.withLock {
        val c = clusters()
        val f = dao.getFace(faceId) ?: return@withLock
        val e = FaceClustering.fromBytes(f.embedding)
        val newId = dao.insertPerson(PersonEntity(createdAt = System.currentTimeMillis()))
        cacheSubtract(c, f)
        dao.setFacePerson(faceId, newId)
        dao.setConfirmed(faceId)
        c.add(newId, e); inCache.add(faceId)
        deleteIfEmptyUnnamed(f.personId)
        AppLogger.i("FaceIndex", "FACE_REMOVED: face $faceId moved out of person ${f.personId} into new cluster $newId (user-confirmed)")
        dao.refreshPersonNames(f.photoUri)
    }

    fun observePeople() = dao.observePeople()
    fun observePerson(id: Long) = dao.observePerson(id)
    fun observeFaces(personId: Long) = dao.observeFacesForPerson(personId)
    suspend fun face(id: Long) = dao.getFace(id)
    suspend fun personName(id: Long) = dao.getPerson(id)?.name
}
