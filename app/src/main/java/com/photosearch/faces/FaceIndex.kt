package com.photosearch.faces

import android.content.Context
import android.graphics.Bitmap
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.AppLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-wide face index: detection/embedding (FaceEngine), incremental clustering (FaceClustering) and
 * all person edits (name, merge, remove a face). One Mutex serialises the worker and the People screen.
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
    private var clustering: FaceClustering? = null

    /** Loads all clusters (sum of member embeddings) once; kept in sync by every mutation below. */
    private suspend fun clusters(): FaceClustering {
        clustering?.let { return it }
        val t0 = System.currentTimeMillis()
        val c = FaceClustering()
        val persons = dao.getAllPersons().associateBy { it.id }
        dao.getAllFaceEmbeddings().groupBy { it.personId }.forEach { (pid, rows) ->
            c.put(pid, persons[pid]?.name != null, rows.map { FaceClustering.fromBytes(it.embedding) })
        }
        AppLogger.i("FaceIndex", "Loaded ${c.size} face clusters in ${System.currentTimeMillis() - t0} ms")
        clustering = c
        return c
    }

    /**
     * Replaces the faces of one photo: detect + embed (outside the lock, slow), then delete the old faces and
     * assign each new face to a person. Returns the comma-separated names of the named people in the photo.
     */
    suspend fun indexFaces(uri: String, upright: Bitmap): String {
        val detected = engine.detectAndEmbed(upright, uri)
        return mutex.withLock {
            val c = clusters()
            // Previous faces of this photo (full re-index) stay in the clusters while the new faces are matched,
            // so a re-detected face lands where it was before (keeps names and "not this person" corrections).
            val old = dao.getFacesForPhoto(uri)
            val now = System.currentTimeMillis()
            for ((i, f) in detected.withIndex()) {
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
                dao.insertFace(FaceEntity(photoUri = uri, boxLeft = f.left, boxTop = f.top, boxRight = f.right, boxBottom = f.bottom,
                    embedding = FaceClustering.toBytes(f.embedding), personId = personId, createdAt = now))
                c.add(personId, f.embedding)
            }
            val touched = HashSet<Long>()
            for (f in old) { c.subtract(f.personId, FaceClustering.fromBytes(f.embedding)); touched.add(f.personId) }
            if (old.isNotEmpty()) dao.deleteFaces(old.map { it.id })
            // clusters that lost their last face because of the re-index (unnamed only; named persons keep their name)
            for (pid in touched) if (c.cluster(pid) == null) {
                val p = dao.getPerson(pid)
                if (p != null && p.name == null) dao.deletePerson(pid)
            }
            if (detected.isNotEmpty() || old.isNotEmpty()) {
                AppLogger.d("FaceIndex", "FACES: $uri -> ${detected.size} faces (${detected.count { !it.aligned }} without landmarks), replaced ${old.size}")
            }
            namesForPhoto(uri)
        }
    }

    private suspend fun namesForPhoto(uri: String): String {
        val faces = dao.getFacesForPhoto(uri)
        return faces.mapNotNull { dao.getPerson(it.personId)?.name?.takeIf { n -> n.isNotBlank() } }.distinct().sorted().joinToString(",")
    }

    private suspend fun refreshPhotos(uris: Collection<String>) {
        for (u in uris) dao.refreshPersonNames(u)
    }

    /**
     * Names a person. If another person already has this name, the two are merged (same person, e.g. a
     * child at different ages). Blank name clears it. Returns the id that now holds the name.
     */
    suspend fun rename(personId: Long, rawName: String): Long = mutex.withLock {
        val c = clusters()
        val name = rawName.trim().ifEmpty { null }
        val existing = if (name == null) null else dao.getAllPersons().firstOrNull { it.id != personId && it.name.equals(name, ignoreCase = true) }
        val uris = dao.getPhotoUrisForPerson(personId)
        if (existing != null) {
            dao.moveFaces(personId, existing.id)
            dao.deletePerson(personId)
            c.merge(personId, existing.id)
            c.setNamed(existing.id, true)
            AppLogger.i("FaceIndex", "PERSON_MERGE: person $personId named '$name' merged into existing person ${existing.id} with the same name (${uris.size} photos)")
            refreshPhotos(uris)
            existing.id
        } else {
            dao.setPersonName(personId, name)
            c.setNamed(personId, name != null)
            AppLogger.i("FaceIndex", "PERSON_NAME: person $personId -> '${name ?: ""}' (${uris.size} photos)")
            refreshPhotos(uris)
            personId
        }
    }

    /** Merges [fromId] into [intoId]; into keeps its name (or takes from's name if it had none). */
    suspend fun merge(fromId: Long, intoId: Long) = mutex.withLock {
        if (fromId == intoId) return@withLock
        val c = clusters()
        val from = dao.getPerson(fromId)
        val into = dao.getPerson(intoId) ?: return@withLock
        val uris = dao.getPhotoUrisForPerson(fromId)
        dao.moveFaces(fromId, intoId)
        dao.deletePerson(fromId)
        c.merge(fromId, intoId)
        if (into.name == null && from?.name != null) dao.setPersonName(intoId, from.name)
        c.setNamed(intoId, (into.name ?: from?.name) != null)
        AppLogger.i("FaceIndex", "PERSON_MERGE: person $fromId '${from?.name ?: ""}' merged into $intoId '${into.name ?: from?.name ?: ""}' (${uris.size} photos)")
        refreshPhotos(uris + dao.getPhotoUrisForPerson(intoId))
    }

    /** "Not this person": moves one face out into its own new unnamed cluster. */
    suspend fun removeFace(faceId: Long) = mutex.withLock {
        val c = clusters()
        val f = dao.getFace(faceId) ?: return@withLock
        val e = FaceClustering.fromBytes(f.embedding)
        val newId = dao.insertPerson(PersonEntity(createdAt = System.currentTimeMillis()))
        dao.setFacePerson(faceId, newId)
        c.subtract(f.personId, e)
        c.add(newId, e)
        if (c.cluster(f.personId) == null) dao.getPerson(f.personId)?.let { if (it.name == null) dao.deletePerson(it.id) }
        AppLogger.i("FaceIndex", "FACE_REMOVED: face $faceId moved out of person ${f.personId} into new cluster $newId")
        dao.refreshPersonNames(f.photoUri)
    }

    fun observePeople() = dao.observePeople()
    fun observePerson(id: Long) = dao.observePerson(id)
    fun observeFaces(personId: Long) = dao.observeFacesForPerson(personId)
    suspend fun face(id: Long) = dao.getFace(id)
}
