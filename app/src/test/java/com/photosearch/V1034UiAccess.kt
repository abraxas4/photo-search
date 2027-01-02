package com.photosearch.ui
import com.photosearch.faces.FaceIndex
object V1034UiAccess {
 fun initial(p: FaceIndex.MultiSplitPlan, ex: Set<Long>?, explicit: Set<Long>, re: Set<Long>) = p.initialExclusions(ex, explicit, re)
}
