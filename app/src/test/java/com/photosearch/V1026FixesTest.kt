
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceEntity
import com.photosearch.data.FaceRejectEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.faces.FaceSplitMath
import com.photosearch.utils.DbBackup
import com.photosearch.utils.Limits
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1026FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var fi: FaceIndex

    @Before
    fun setUp() {
        PhotoDatabase.closeInstance()
        val f = FaceIndex::class.java.getDeclaredField("instance"); f.isAccessible = true; f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        java.io.File(ctx.filesDir, DbBackup.BACKUP_DIR).deleteRecursively()
        db = PhotoDatabase.getInstance(ctx)
        fi = FaceIndex.get(ctx)
    }

    private fun v(vararg xs: Float): FloatArray { val a = FloatArray(128); xs.forEachIndexed { i, x -> a[i] = x }; return FaceClustering.l2normalize(a) }
    private fun mix(a: FloatArray, b: FloatArray, wa: Float, wb: Float) = FaceClustering.l2normalize(FloatArray(128) { wa * a[it] + wb * b[it] })
    private fun near(base: FloatArray, k: Float, axis: Int) = mix(base, v(*FloatArray(4).also { it[axis] = 1f }), 1f, k)
    private val D = v(1f, 0f, 0f, 0f)
    private val N = v(0.75f, 0.66f, 0f, 0f)
    private fun src(p: String) = java.io.File("src/main/java/com/photosearch/$p").readText()
    private fun backups(tag: String) = java.io.File(ctx.filesDir, DbBackup.BACKUP_DIR).listFiles()?.count { it.name.contains(tag) } ?: 0

    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))
    private suspend fun photo(uri: String) {
        db.photoDao().insertPhoto(PhotoEntity(contentUri = uri, dateModified = 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1))
    }
    private suspend fun face(uri: String, e: FloatArray, p: Long, confirmed: Int = 0): Long {
        photo(uri)
        return db.faceDao().insertFace(FaceEntity(photoUri = uri, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = 1))
    }

    // ---------- HIGH: old per-face 빼기 ----------
    @Test
    fun removeWithCheckedLookalikesOnlyRemovesAndLearnsCheckedOnesAndBacksUp() = runBlocking {
        val dao = db.faceDao()
        val munjun = person("문준")
        repeat(3) { face("m$it", near(D, 0.02f * it, 3), munjun, confirmed = 1) }
        val w = (0..2).map { face("w$it", near(N, 0.02f * it, 3), munjun) }
        val plan = fi.planRemove(w[0])!!
        assertTrue(plan.removes.count { !it.picked } >= 2)
        assertEquals(0, backups("face_remove"))
        assertTrue(fi.applyRemove(plan, checkedLookalikes = emptySet()))
        assertEquals(1, backups("face_remove"))
        assertNotEquals(munjun, dao.getFace(w[0])!!.personId)
        assertEquals(munjun, dao.getFace(w[1])!!.personId)
        assertEquals(munjun, dao.getFace(w[2])!!.personId)
        assertEquals(0, dao.getFace(w[1])!!.confirmed)          // unchecked look-alikes are not confirmed either
        assertEquals(setOf(w[0]), dao.getRejectsForPerson(munjun).map { it.faceId }.toSet())
    }

    @Test
    fun removeWithOneCheckedLookalikeLearnsOnlyThatOne() = runBlocking {
        val dao = db.faceDao()
        val munjun = person("문준")
        repeat(3) { face("m$it", near(D, 0.02f * it, 3), munjun, confirmed = 1) }
        val w = (0..2).map { face("w$it", near(N, 0.02f * it, 3), munjun) }
        val plan = fi.planRemove(w[0])!!
        assertTrue(fi.applyRemove(plan, checkedLookalikes = setOf(w[1])))
        assertNotEquals(munjun, dao.getFace(w[1])!!.personId)
        assertEquals(munjun, dao.getFace(w[2])!!.personId)
        assertEquals(setOf(w[0], w[1]), dao.getRejectsForPerson(munjun).map { it.faceId }.toSet())
    }

    @Test
    fun removeDialogStartsLookalikesUncheckedAndPassesCheckedSet() {
        val ui = src("ui/PeopleScreen.kt")
        val dialog = ui.substring(ui.indexOf("removePlan?.let { rp ->"))
        assertTrue(dialog.contains("var checked by remember(rp) { mutableStateOf(emptySet<Long>()) }"))
        assertTrue(dialog.contains("rp.removes.filter { it.picked || it.faceId in checked }"))
        assertTrue(dialog.contains("vm.applyRemoveChecked(rp, ck)"))
        assertFalse(dialog.substringBefore("if (askForget)").contains("kept"))
    }

    // ---------- MEDIUM 1: confirmation screen ----------
    @Test
    fun selectionGoesThroughConfirmationScreenThatExcludesSourceAnchorsUntilIncluded() {
        val ui = src("ui/FaceSplitUi.kt")
        assertTrue(ui.contains("onClick = { multi = selected }"))
        assertTrue(ui.contains("MultiSplitConfirmScreen("))
        assertTrue(ui.contains("confirm = selected to t.id"))
        val c = ui.substring(ui.indexOf("fun SplitConfirmScreen"))
        assertTrue(c.contains("vm.currentFacesForSelection(sourcePersonId)"))
        assertTrue(src("ui/AnchorSelection.kt").contains("id !in anchors || id in includedAnchors"))
        assertTrue(c.contains("FACE_SPLIT_ANCHOR_SELECTED"))
        assertTrue(c.contains("onConfirm(finalIds, allowed)"))
    }

    // ---------- MEDIUM 2: top-1 among other persons ----------
    @Test
    fun otherPersonRuleIsTopOneWithoutMargin() {
        // another person scores 0.70, N scores 0.75: within 0.10 but N is top-1 -> proposed
        assertEquals(FaceSplitMath.Verdict.PROPOSE, FaceSplitMath.judge(0.3f, 0.75f, 0.70f, 0.10f))
        assertEquals(FaceSplitMath.Verdict.PROPOSE, FaceSplitMath.judge(0.3f, 0.75f, 0.75f, 0.10f))
        assertEquals(FaceSplitMath.Verdict.NOT_BEST_OTHER, FaceSplitMath.judge(0.3f, 0.75f, 0.76f, 0.10f))
        // margin still applies against the source
        assertEquals(FaceSplitMath.Verdict.MARGIN_SOURCE, FaceSplitMath.judge(0.70f, 0.75f, 0.70f, 0.10f))
        assertTrue(Limits.FACE_SPLIT_BEAT_ALL_RULE.contains("top-1"))
    }

    @Test
    fun fragmentsOfSameChildDoNotBlockTarget() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        repeat(3) { face("da$it", near(D, 0.03f * it, 3), dong, confirmed = 1) }
        val n = person(null)
        repeat(3) { face("na$it", near(N, 0.03f * it, 3), n, confirmed = 1) }
        // two fragments of the same child N, almost as similar
        repeat(2) { k ->
            val frag = person(null)
            repeat(3) { face("fr$k-$it", near(N, 0.02f * it + 0.01f * k, 2), frag, confirmed = 1) }
        }
        val cand = face("nx", near(N, 0.02f, 3), dong)
        val plan = fi.planSplitCleanup(dong, n)!!
        val ids = (plan.proposed + plan.notInAnchors).map { it.faceId }
        assertTrue("candidate for N blocked by fragments: ${plan.ambiguous.map { it.faceId to it.reason }}", cand in ids)
        assertTrue(plan.similarUnnamed.isNotEmpty())
        assertTrue(dao.getFace(cand)!!.personId == dong)
    }

    // ---------- MEDIUM 3: destination shown ----------
    @Test
    fun generalPreviewShowsDestinationAndGroupsByIt() {
        val ui = src("ui/FaceSplitUi.kt")
        assertTrue(ui.contains("lst.groupBy { it.destPersonId ?: -1L }"))
        assertTrue(ui.contains("if (plan.isGeneral && x.destPersonId != null) Text(\"→ "))
        assertTrue(ui.contains("checked = if (on) checked - x.faceId else checked + x.faceId"))
    }

    // ---------- MEDIUM 4: reclassify ignores '아님' memory ----------
    @Test
    fun reclassifyDoesNotProposeUnassignBecauseOfPollutedRejectMemory() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        repeat(3) { face("da$it", near(D, 0.03f * it, 3), dong, confirmed = 1) }
        val d = face("dx", near(D, 0.02f, 2), dong)
        dao.insertReject(FaceRejectEntity(personId = dong, faceId = d, embedding = FaceClustering.toBytes(near(D, 0.02f, 2)), createdAt = 1))
        val rc = fi.planReclassify()
        assertFalse(rc.changes.any { it.faceId == d })
    }

    @Test
    fun reclassifyAnchorLabelsNameUnnamedPersonsAndCountOnlyNamedWithoutAnchors() = runBlocking {
        val dong = person("동휘")
        repeat(2) { face("da$it", near(D, 0.03f * it, 3), dong, confirmed = 1) }
        val n = person(null)
        repeat(2) { face("na$it", near(N, 0.03f * it, 3), n, confirmed = 1) }
        person(null)                       // unnamed, no anchors: not counted
        person("엄마")                     // named, no anchors: counted
        val rc = fi.planReclassify()
        assertTrue(rc.anchorsPerPerson.values.any { it.first == "이름 없음 $n" })
        assertTrue(rc.anchorsPerPerson.values.none { it.first.isBlank() })
        assertEquals(1, rc.skippedNoAnchor)
    }

    // ---------- LOWs ----------
    @Test
    fun anchorSaveShownForNamedPersonsAndAmbiguousHasNoCheckAll() {
        val ui = src("ui/FaceSplitUi.kt")
        assertFalse(ui.contains("TextButton(enabled = selected.isNotEmpty(), onClick = { confirmAnchors = selected }) { Text(\"이 폴더 주인(\${PeoplePicker.label(person)})의 기준 얼굴로 저장\") }"))
        assertFalse(ui.contains("if (person.name.isNullOrBlank()) TextButton(enabled = selected.isNotEmpty(), onClick = { onSaveAnchors(selected) })"))
        assertTrue(ui.contains("if (allowAll) TextButton(onClick = {"))
        assertTrue(ui.contains("sections.add(Triple(\"애매한 얼굴\", plan.ambiguous, false))"))
    }

    @Test
    fun anchorSaveWorksForNamedPersonFaces() = runBlocking {
        val dong = person("동휘")
        val a = face("a", D, dong)
        val b = face("b", near(D, 0.02f, 3), dong)
        fi.confirmFacesAsAnchors(setOf(a, b))
        assertEquals(1, db.faceDao().getFace(a)!!.confirmed)
        assertEquals(1, db.faceDao().getFace(b)!!.confirmed)
    }

    // ---------- logging ----------
    @Test
    fun generalCheckWritesCleanupPlanCauseLog() {
        val fi = src("faces/FaceIndex.kt")
        assertTrue(fi.contains("FACE_CLEANUP_PLAN: person \$sourceId (\${all.size} unconfirmed examined, anchor-based v1.0.27, low and likeRemoved counted independently)"))
        assertTrue(fi.contains("FACE_REMOVE_CHECKED_ONLY"))
        assertTrue(fi.contains("FACE_RECLASSIFY_REJECTS_IGNORED"))
    }
}
