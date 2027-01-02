
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.*
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.faces.MultiSplitMath
import com.photosearch.utils.Limits
import java.util.Calendar
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1033FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var fi: FaceIndex
    private var seq = 0

    @Before fun setUp() {
        PhotoDatabase.closeInstance()
        val f = FaceIndex::class.java.getDeclaredField("instance"); f.isAccessible = true; f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("anchor_undo", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("db_backup_policy", Context.MODE_PRIVATE).edit().clear().commit()
        db = PhotoDatabase.getInstance(ctx)
        fi = FaceIndex.get(ctx)
    }

    private fun v(vararg xs: Float): FloatArray { val a = FloatArray(128); xs.forEachIndexed { i, x -> a[i] = x }; return FaceClustering.l2normalize(a) }
    private val D = v(1f)
    private val N = v(0f, 1f)
    private val T = v(0f, 0f, 1f)
    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))
    private suspend fun face(e: FloatArray, p: Long, confirmed: Int = 0, year: Int? = 2024, aligned: Int = 1): Long {
        val u = "v33-${seq++}"
        val t = year?.let { Calendar.getInstance().apply { set(it, 5, 1) }.timeInMillis }
        db.photoDao().insertPhoto(PhotoEntity(contentUri = u, dateModified = t ?: 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = t))
        return db.faceDao().insertFace(FaceEntity(photoUri = u, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = aligned))
    }
    private suspend fun anchors(p: Long, n: Int = 3, year: Int? = 2024) { repeat(n) { face(D, p, 1, year) } }

    private fun brute(items: List<MultiSplitMath.Item>, threshold: Float): List<List<Long>> {
        val groups = items.sortedBy { it.id }.map { mutableListOf(it) }.toMutableList()
        while (groups.size > 1) {
            var best = -2f
            var bi = -1
            var bj = -1
            for (i in groups.indices) for (j in i + 1 until groups.size) {
                var sum = 0f
                for (a in groups[i]) for (b in groups[j]) sum += FaceClustering.cosine(a.embedding, b.embedding)
                val avg = sum / (groups[i].size * groups[j].size)
                if (avg < threshold) continue
                val photos = groups[i].map { it.photoUri }.toHashSet()
                if (groups[j].any { it.photoUri in photos }) continue
                if (avg > best) { best = avg; bi = i; bj = j }
            }
            if (bi < 0) break
            groups[bi].addAll(groups[bj])
            groups.removeAt(bj)
        }
        return groups.map { g -> g.map { it.id }.sorted() }.sortedBy { it.first() }
    }

    @Test fun fastClusteringMatchesBruteForce() {
        val rnd = Random(7)
        repeat(25) { trial ->
            val n = 8 + rnd.nextInt(30)
            val items = (0 until n).map { i ->
                val e = FloatArray(128) { rnd.nextFloat() - 0.5f }
                MultiSplitMath.Item(i.toLong() + 1, "p${i % 5}-${trial}", FaceClustering.l2normalize(e))
            }
            assertEquals("trial $trial", brute(items, 0.60f), MultiSplitMath.cluster(items, 0.60f))
            assertEquals("trial loose $trial", brute(items, 0.15f), MultiSplitMath.cluster(items, 0.15f))
        }
    }

    @Test fun clusteringThousandsOfFacesIsFast() {
        fun make(n: Int): List<MultiSplitMath.Item> {
            val rnd = Random(n)
            return (0 until n).map { i ->
                val e = FloatArray(128)
                val base = i % 12
                e[base] = 1f
                for (k in 0 until 128) e[k] += (rnd.nextFloat() - 0.5f) * 0.15f
                MultiSplitMath.Item(i.toLong() + 1, "photo-$i", FaceClustering.l2normalize(e))
            }
        }
        val a = make(1000)
        val b = make(3000)
        MultiSplitMath.cluster(make(200))
        val t1 = System.nanoTime()
        val g1 = MultiSplitMath.cluster(a)
        val ms1 = (System.nanoTime() - t1) / 1_000_000
        val t2 = System.nanoTime()
        val g3 = MultiSplitMath.cluster(b)
        val ms3 = (System.nanoTime() - t2) / 1_000_000
        println("PERF cluster 1000 faces: ${ms1} ms, groups=${g1.size}; 3000 faces: ${ms3} ms, groups=${g3.size}")
        val dir = java.nio.file.Files.createTempDirectory("v1033-perf").toFile()
        try {
            val out = java.io.File(dir, "perf.txt")
            val text = "1000=${ms1}ms groups=${g1.size}\n3000=${ms3}ms groups=${g3.size}\n"
            out.writeText(text)
            assertEquals(text, out.readText())
        } finally {
            dir.deleteRecursively()
        }
        assertTrue(g1.isNotEmpty())
        assertTrue(g3.isNotEmpty())
        assertTrue("1000 faces took ${ms1} ms", ms1 < 15000)
        assertTrue("3000 faces took ${ms3} ms", ms3 < 60000)
    }

    @Test fun undoAfterReanalysisRestoresAndKeepsRecordIfNothingRestored() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        val dest = db.faceDao().getFace(a)!!.personId
        val uri = db.faceDao().getFace(a)!!.photoUri
        db.faceDao().insertAssignment(FaceAssignmentEntity(faceId = a, personId = dest, source = "reindex", path = "REINDEX_KEPT", createdAt = 2, photoUri = uri))
        db.faceDao().insertAssignment(FaceAssignmentEntity(faceId = b, personId = dest, source = "reindex", path = "REINDEX_KEPT", createdAt = 2, photoUri = db.faceDao().getFace(b)!!.photoUri))
        assertEquals(2, fi.undoMultiSplit(dong, r.opId))
        assertEquals(dong, db.faceDao().getFace(a)!!.personId)
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId == a || it.faceId == b })

        val c = face(N, dong)
        val d = face(N, dong)
        val plan2 = fi.planMultiSplit(dong, setOf(c, d))!!
        val r2 = fi.applyMultiSplit(dong, plan2.groups.map { it.faceIds }, setOf(c, d), emptySet())!!
        val dest2 = db.faceDao().getFace(c)!!.personId
        db.faceDao().setFacePerson(c, dong)
        db.faceDao().setFacePerson(d, dong)
        // user moved them back already, so undo restores nothing
        assertEquals(0, fi.undoMultiSplit(dong, r2.opId))
        assertTrue(fi.multiSplitUndoHistory(dong).any { it.opId == r2.opId })
        assertEquals(dong, db.faceDao().getFace(c)!!.personId)
        assertNotEquals(dest2, -1L)
    }

    @Test fun previouslyConfirmedFaceIsExcludedAndNotAnchorOfNewPerson() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val legacy = face(T, dong, confirmed = 1)
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(legacy, a, b))!!
        assertTrue(legacy in plan.defaultExcluded)
        val skipped = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(legacy, a, b), emptySet())!!
        assertEquals(dong, db.faceDao().getFace(legacy)!!.personId)
        val moved = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(legacy), setOf(legacy))!!
        assertEquals(1, moved.moved)
        assertEquals(0, db.faceDao().getFace(legacy)!!.confirmed)
        assertNotEquals(dong, db.faceDao().getFace(legacy)!!.personId)
        assertEquals(2, skipped.moved)
    }

    @Test fun childhoodWarningGroupIsNotLearnedUnlessConfirmed() = runBlocking {
        val dong = person("동휘")
        anchors(dong, 3, 2024)
        val a = face(N, dong, year = 2016)
        val b = face(N, dong, year = 2016)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        assertTrue(plan.groups.any { it.warnYoung })
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        assertEquals(2, r.moved)
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId == a || it.faceId == b })

        val c = face(T, dong, year = 2016)
        val d = face(T, dong, year = 2016)
        val plan2 = fi.planMultiSplit(dong, setOf(c, d))!!
        assertTrue(plan2.groups.any { it.warnYoung })
        fi.applyMultiSplit(dong, plan2.groups.map { it.faceIds }, setOf(c, d), emptySet(), youngConfirmed = setOf(c, d))!!
        assertTrue(db.faceDao().getRejectsForPerson(dong).any { it.faceId == c })
    }

    @Test fun detachReusesClustersAndUiKeepsState() {
        val ui = java.io.File("src/main/java/com/photosearch/ui/FaceSplitUi.kt").readText()
        val confirm = ui.substring(ui.indexOf("fun MultiSplitConfirmScreen"))
        assertTrue(confirm.contains("FlowRow("))
        assertTrue(confirm.contains("onLongClick"))
        assertTrue(confirm.contains("enabled = canMove"))
        assertTrue(confirm.contains("취소"))
        assertTrue(ui.contains("backToSelection(excluded, \"multi-split\")"))
        assertTrue(ui.contains("initialDetached = multiDetached"))
        assertFalse(ui.contains("onClick = { confirmAnchors = selected }"))
        val similar = ui.substring(ui.indexOf("fun SimilarSplitScreen"))
        assertTrue(similar.contains("같은 사진 규칙 · 옮기지 않음"))
        assertTrue(similar.contains("covers[dest]"))
        val people = java.io.File("src/main/java/com/photosearch/ui/PeopleScreen.kt").readText()
        assertTrue(people.contains("비슷한 얼굴 다시 찾기"))
        assertTrue(people.contains("n == -5"))
        val limits = java.io.File("src/main/java/com/photosearch/utils/Limits.kt").readText()
        assertTrue(limits.contains("FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS"))
        assertTrue(limits.contains("approved by user 2027-01-02 23:58 KST"))
        assertFalse(limits.contains("NEEDS APPROVAL"))
        assertTrue(Limits.FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS)
    }

    @Test fun similarApplyKeepsShownDestination() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet(), youngConfirmed = plan.groups.flatMap { it.faceIds }.toSet())!!
        val near = face(N, dong)
        val sp = fi.planSimilarSplit(dong, r.opId)!!
        val cand = sp.candidates.first { it.faceId == near }
        val other = person(null)
        val changed = sp.copy(candidates = sp.candidates.map { if (it.faceId == near) it.copy(destPersonId = other) else it })
        val moved = fi.applySimilarSplit(changed, setOf(near), changed.prechecked)
        assertEquals(0, moved)
        assertEquals(dong, db.faceDao().getFace(near)!!.personId)
        assertEquals(cand.destPersonId, db.faceDao().getFace(a)!!.personId)
    }
}
