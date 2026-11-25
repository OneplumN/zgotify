package com.github.gotify.messages.provider

import com.github.gotify.client.model.Message

internal data class MessageWithImage(
    val message: Message,
    val image: String?,
    val personalStatus: String? = null,
    val unread: Boolean = false,
    val selected: Boolean = false,
    val selecting: Boolean = false,
    val workflowStatus: String? = null,
    val workflowActor: String? = null,
    val sourceName: String? = null,
)
