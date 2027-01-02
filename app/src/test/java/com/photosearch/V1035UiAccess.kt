package com.photosearch.ui
import com.photosearch.faces.FaceIndex
object V1035UiAccess {
 fun initial(p: FaceIndex.MultiSplitPlan, ex: Set<Long>?, explicit: Set<Long>, re: Set<Long>) = p.initialExclusions(ex, explicit, re)
 fun reasons(p: FaceIndex.MultiSplitPlan, ex: Set<Long>, label: String) = p.exclusionReasons(ex, label)
}
