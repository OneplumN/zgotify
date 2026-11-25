package com.github.gotify.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.text.format.DateUtils
import android.text.util.Linkify
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.preference.PreferenceManager
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import coil.ImageLoader
import coil.load
import com.github.gotify.MarkwonFactory
import com.github.gotify.R
import com.github.gotify.Settings
import com.github.gotify.Utils
import com.github.gotify.client.model.Message
import com.github.gotify.databinding.MessageItemBinding
import com.github.gotify.databinding.MessageItemCompactBinding
import com.github.gotify.messages.provider.MessageWithImage
import io.noties.markwon.Markwon
import java.text.DateFormat
import java.time.OffsetDateTime
import java.util.Date

internal class ListMessageAdapter(
    private val context: Context,
    private val settings: Settings,
    private val imageLoader: ImageLoader,
    private val personalActions: Boolean = false,
    private val openPersonal: ((Long) -> Unit)? = null,
    private val selectPersonal: ((Long) -> Unit)? = null,
    private val personalMenu: ((Long, View) -> Unit)? = null,
    private val delete: Delete
) : ListAdapter<MessageWithImage, ListMessageAdapter.ViewHolder>(DiffCallback) {
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    private val markwon: Markwon = MarkwonFactory.createForMessage(context, imageLoader)

    private val timeFormatRelative =
        context.resources.getString(R.string.time_format_value_relative)
    private val timeFormatPrefsKey = context.resources.getString(R.string.setting_key_time_format)

    private var messageLayout = 0

    init {
        val messageLayoutPrefsKey = context.resources.getString(R.string.setting_key_message_layout)
        val messageLayoutNormal = context.resources.getString(R.string.message_layout_value_normal)
        val messageLayoutSetting = prefs.getString(messageLayoutPrefsKey, messageLayoutNormal)

        messageLayout = if (messageLayoutSetting == messageLayoutNormal) {
            R.layout.message_item
        } else {
            R.layout.message_item_compact
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val layoutInflater = LayoutInflater.from(parent.context)
        val holder = if (messageLayout == R.layout.message_item) {
            val binding = MessageItemBinding.inflate(layoutInflater, parent, false)
            ViewHolder(binding)
        } else {
            val binding = MessageItemCompactBinding.inflate(layoutInflater, parent, false)
            ViewHolder(binding)
        }
        if (personalActions) {
            val layout = holder.itemView as ConstraintLayout
            ConstraintSet().apply {
                clone(layout)
                connect(R.id.message_title, ConstraintSet.END, R.id.message_delete, ConstraintSet.START)
                setVisibility(R.id.message_date, View.GONE)
                if (messageLayout == R.layout.message_item) {
                    connect(R.id.message_image, ConstraintSet.TOP, R.id.message_status, ConstraintSet.BOTTOM,
                        (8 * context.resources.displayMetrics.density).toInt())
                }
                clear(R.id.message_delete, ConstraintSet.BOTTOM)
                val touchSize = (48 * context.resources.displayMetrics.density).toInt()
                constrainWidth(R.id.message_delete, touchSize)
                constrainHeight(R.id.message_delete, touchSize)
                applyTo(layout)
            }
        }
        return holder
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val message = currentList[position]
        if (personalActions) {
            holder.message.autoLinkMask = 0
            holder.message.setTextIsSelectable(false)
            if (Extras.useMarkdown(message.message)) markwon.setMarkdown(holder.message, message.message.message)
            else holder.message.text = message.message.message
            holder.message.movementMethod = null
            holder.message.maxLines = 2
            holder.message.ellipsize = android.text.TextUtils.TruncateAt.END
        } else if (Extras.useMarkdown(message.message)) {
            holder.message.autoLinkMask = 0
            markwon.setMarkdown(holder.message, message.message.message)
        } else {
            holder.message.autoLinkMask = Linkify.WEB_URLS
            holder.message.text = message.message.message
        }
        holder.title.text = message.message.title
        val defaultImage = if (personalActions) R.drawable.gotify else R.drawable.ic_alarm
        if (message.image != null) {
            val url = Utils.resolveAbsoluteUrl("${settings.url}/", message.image)
            holder.image.load(url, imageLoader) {
                error(defaultImage)
                placeholder(R.drawable.ic_placeholder)
            }
        } else {
            holder.image.load(defaultImage, imageLoader)
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val timeFormat = prefs.getString(timeFormatPrefsKey, timeFormatRelative)
        if (!personalActions) {
            holder.setDateTime(message.message.date, timeFormat == timeFormatRelative)
            holder.date.setOnClickListener { holder.switchTimeFormat() }
        }

        holder.delete.setOnClickListener {
            delete.delete(message.message)
        }
        if (personalActions) {
            holder.delete.visibility = if (message.selecting) View.INVISIBLE else View.VISIBLE
            holder.delete.setImageResource(androidx.appcompat.R.drawable.abc_ic_menu_overflow_material)
            holder.delete.contentDescription = context.getString(R.string.personal_message_actions)
            val ripple = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            holder.delete.setBackgroundResource(ripple.resourceId)
            holder.delete.setOnClickListener { personalMenu?.invoke(message.message.id, it) }
            holder.title.setTypeface(null, if (message.unread) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            holder.status.visibility = View.VISIBLE
            holder.status.text = personalStatus(message, holder.status.currentTextColor,
                ViewHolder.formatDate(message.message.date, timeFormat == timeFormatRelative))
            val color = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.colorControlHighlight, color, true)
            holder.itemView.setBackgroundColor(if (message.selected) color.data else android.graphics.Color.TRANSPARENT)
            holder.itemView.isActivated = message.selected
            holder.itemView.setOnClickListener { openPersonal?.invoke(message.message.id) }
            holder.title.setOnClickListener { openPersonal?.invoke(message.message.id) }
            holder.message.setOnClickListener { openPersonal?.invoke(message.message.id) }
            holder.status.setOnClickListener { openPersonal?.invoke(message.message.id) }
            holder.image.setOnClickListener { openPersonal?.invoke(message.message.id) }
            val select = View.OnLongClickListener { selectPersonal?.invoke(message.message.id); true }
            holder.itemView.setOnLongClickListener(select)
            holder.title.setOnLongClickListener(select)
            holder.message.setOnLongClickListener(select)
            holder.status.setOnLongClickListener(select)
            holder.image.setOnLongClickListener(select)
        }
    }

    override fun getItemId(position: Int): Long {
        val currentItem = currentList[position]
        return currentItem.message.id
    }

    // Fix for message not being selectable (https://issuetracker.google.com/issues/37095917)
    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (personalActions) return
        holder.message.isEnabled = false
        holder.message.isEnabled = true
    }

    private fun personalStatus(message: MessageWithImage, normalColor: Int, time: String): CharSequence {
        val result = android.text.SpannableStringBuilder()
        val read = if (message.unread) "未读" else "已读"
        val primary = com.google.android.material.color.MaterialColors.getColor(
            context, com.google.android.material.R.attr.colorPrimary, normalColor)
        result.append(read)
        if (message.unread) {
            result.setSpan(android.text.style.ForegroundColorSpan(primary), 0, read.length, 0)
            result.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, read.length, 0)
        }
        message.workflowStatus?.let { status ->
            result.append("  |  ")
            val start = result.length
            result.append(com.github.gotify.personal.workflowLabel(status))
            if (status != "pending") message.workflowActor?.let { result.append(" · ").append(it) }
            if (status != "pending") {
                val color = if (status == "in_progress") primary else
                    com.google.android.material.color.MaterialColors.getColor(
                        context, com.google.android.material.R.attr.colorTertiary, normalColor)
                result.setSpan(android.text.style.ForegroundColorSpan(color), start, result.length, 0)
                result.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, result.length, 0)
            }
        }
        message.personalStatus?.let { result.append("  ·  ").append(it) }
        message.sourceName?.let { result.append("  ·  ").append(it) }
        result.append("  ·  ").append(time)
        return result
    }

    class ViewHolder(binding: ViewBinding) : RecyclerView.ViewHolder(binding.root) {
        lateinit var image: ImageView
        lateinit var message: TextView
        lateinit var title: TextView
        lateinit var date: TextView
        lateinit var status: TextView
        lateinit var delete: ImageButton

        private var relativeTimeFormat = true
        private lateinit var dateTime: OffsetDateTime

        init {
            enableCopyToClipboard()
            if (binding is MessageItemBinding) {
                image = binding.messageImage
                message = binding.messageText
                title = binding.messageTitle
                date = binding.messageDate
                status = binding.messageStatus
                delete = binding.messageDelete
            } else if (binding is MessageItemCompactBinding) {
                image = binding.messageImage
                message = binding.messageText
                title = binding.messageTitle
                date = binding.messageDate
                status = binding.messageStatus
                delete = binding.messageDelete
            }
        }

        fun switchTimeFormat() {
            relativeTimeFormat = !relativeTimeFormat
            updateDate()
        }

        fun setDateTime(dateTime: OffsetDateTime, relativeTimeFormatPreference: Boolean) {
            this.dateTime = dateTime
            relativeTimeFormat = relativeTimeFormatPreference
            updateDate()
        }

        private fun updateDate() {
            date.text = formatDate(dateTime, relativeTimeFormat)
        }

        companion object {
            fun formatDate(dateTime: OffsetDateTime, relativeTimeFormat: Boolean): String = if (relativeTimeFormat) {
                // Relative time format
                Utils.dateToRelative(dateTime)
            } else {
                // Absolute time format
                val time = dateTime.toInstant().toEpochMilli()
                val date = Date(time)
                if (DateUtils.isToday(time)) {
                    DateFormat.getTimeInstance(DateFormat.SHORT).format(date)
                } else {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(date)
                }
            }

        }

        private fun enableCopyToClipboard() {
            super.itemView.setOnLongClickListener { view: View ->
                val clipboard = view.context
                    .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
                val clip = ClipData.newPlainText("GotifyMessageContent", message.text.toString())
                if (clipboard != null) {
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(
                        view.context,
                        view.context.getString(R.string.message_copied_to_clipboard),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                true
            }
        }
    }

    object DiffCallback : DiffUtil.ItemCallback<MessageWithImage>() {
        override fun areItemsTheSame(
            oldItem: MessageWithImage,
            newItem: MessageWithImage
        ): Boolean {
            return oldItem.message.id == newItem.message.id
        }

        override fun areContentsTheSame(
            oldItem: MessageWithImage,
            newItem: MessageWithImage
        ): Boolean {
            return oldItem == newItem
        }
    }

    fun interface Delete {
        fun delete(message: Message)
    }
}
