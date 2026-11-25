package com.github.gotify.personal

import com.github.gotify.client.model.Message
import com.github.gotify.messages.provider.MessageWithImage
import com.zgotify.app.InboxRow
import java.time.OffsetDateTime

internal fun workflowLabel(status: String) = when (status) {
    "in_progress" -> "处理中"
    "resolved" -> "已处理"
    else -> "未处理"
}

internal val workflowStatuses = listOf("pending", "in_progress", "resolved")

internal fun InboxRow.presentation(): MessageWithImage {
    val item = message
    val display = Message(item.topicId, OffsetDateTime.parse(item.createdAt), item.id)
        .title(item.title)
        .message(item.body)
        .priority(item.priority.toLong())
    if (item.contentType == "text/markdown") {
        display.putExtrasItem("client::display", mapOf("contentType" to "text/markdown"))
    }
    val status = buildList {
        if (item.state.favorite) add("收藏")
        if (item.state.hidden) add("已隐藏")
        pending?.let { add(if (it.conflict || it.problem != null) "待处理" else "待同步") }
    }.joinToString(" · ")
    return MessageWithImage(display, null, status.ifEmpty { null }, unread = !item.state.read,
        workflowStatus = item.workflow?.status, workflowActor = item.workflow?.actorName)
}
