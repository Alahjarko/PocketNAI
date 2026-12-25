package net.pocketnai.domain.agent

import kotlinx.serialization.Serializable
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.ChatToolPermission

typealias GenerationPermission = ChatToolPermission

fun GenerationPermission.allowsAuto(imageCount: Int, isComic: Boolean, isInpaint: Boolean = false): Boolean = when {
    isInpaint -> false
    this == ChatToolPermission.ASK -> false
    this == ChatToolPermission.SINGLE_IMAGE -> imageCount == 1 && !isComic
    this == ChatToolPermission.FULL -> true
    else -> false
}

@Serializable
enum class ComicAccessLevel {
    NONE, READ, EDIT;

    val canRead: Boolean get() = this != NONE
    val canEdit: Boolean get() = this == EDIT
    val label: String get() = when (this) {
        NONE -> "不共享"
        READ -> "只读"
        EDIT -> "可编辑"
    }
}

@Serializable
data class AgentPermissionsSnapshot(
    val generation: GenerationPermission = ChatToolPermission.ASK,
    val comicAccess: Map<String, ComicAccessLevel> = emptyMap(),
    val visionReviewEnabled: Boolean = true,
) {
    internal fun checkWrite(bookId: String) {
        if (comicAccess[bookId] == ComicAccessLevel.READ)
            throw ChatFailure("该作品当前为只读权限，请在权限设置中切换为可编辑")
    }

    internal fun checkVision() {
        if (!visionReviewEnabled) throw ChatFailure("已关闭看图审图权限，请在权限设置中开启")
    }
}
