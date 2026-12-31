package com.example.scamguard

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import com.example.scamguard.databinding.ItemCallLogGroupBinding
import com.example.scamguard.databinding.ItemRecordingBinding
import com.example.scamguard.databinding.ItemSectionHeaderBinding
import kotlinx.coroutines.CoroutineScope

/**
 * Multi-view-type Recents adapter with DiffUtil, calendar section headers,
 * grouped consecutive calls, async contact photos, and single-row inline expansion.
 */
class RecentsAdapter(
    private val imageScope: CoroutineScope,
    private val onCallClick: (phoneNumber: String) -> Unit,
    private val onMessageClick: (phoneNumber: String) -> Unit,
    private val onHistoryClick: (group: GroupedCallLogItem) -> Unit,
    private val onShieldActionClick: (group: GroupedCallLogItem) -> Unit,
    private val onRecordingClick: (recording: CallRecordingItem) -> Unit,
    private val onLongClick: (phoneNumber: String, displayName: String) -> Unit
) : ListAdapter<RecentsListItem, RecyclerView.ViewHolder>(DiffCallback) {

    private var expandedGroupKey: String? = null
    private var attachedRecyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        attachedRecyclerView = null
    }

    fun collapseExpanded() {
        val prevKey = expandedGroupKey ?: return
        expandedGroupKey = null
        val prevIdx = currentList.indexOfFirst { it is RecentsListItem.CallGroup && it.group.groupKey == prevKey }
        if (prevIdx >= 0) notifyItemChanged(prevIdx, PAYLOAD_EXPAND)
    }

    private fun toggleExpanded(groupKey: String) {
        val prevKey = expandedGroupKey
        expandedGroupKey = if (prevKey == groupKey) null else groupKey

        attachedRecyclerView?.let { rv ->
            val transition = AutoTransition().apply {
                duration = 170L
                excludeTarget(RecyclerView::class.java, true)
            }
            TransitionManager.beginDelayedTransition(rv, transition)
        }

        if (prevKey != null) {
            val prevIdx = currentList.indexOfFirst { it is RecentsListItem.CallGroup && it.group.groupKey == prevKey }
            if (prevIdx >= 0) notifyItemChanged(prevIdx, PAYLOAD_EXPAND)
        }
        if (expandedGroupKey != null) {
            val newIdx = currentList.indexOfFirst {
                it is RecentsListItem.CallGroup && it.group.groupKey == expandedGroupKey
            }
            if (newIdx >= 0) notifyItemChanged(newIdx, PAYLOAD_EXPAND)
        }
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is RecentsListItem.Header -> VIEW_TYPE_HEADER
        is RecentsListItem.CallGroup -> VIEW_TYPE_CALL_GROUP
        is RecentsListItem.RecordingEntry -> VIEW_TYPE_RECORDING
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_HEADER -> HeaderVH(ItemSectionHeaderBinding.inflate(inflater, parent, false))
            VIEW_TYPE_RECORDING -> RecordingVH(ItemRecordingBinding.inflate(inflater, parent, false))
            else -> CallGroupVH(ItemCallLogGroupBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is RecentsListItem.Header -> (holder as HeaderVH).bind(item)
            is RecentsListItem.CallGroup -> (holder as CallGroupVH).bind(item.group, item.group.groupKey == expandedGroupKey)
            is RecentsListItem.RecordingEntry -> (holder as RecordingVH).bind(item.recording)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_EXPAND) && holder is CallGroupVH) {
            val item = getItem(position) as? RecentsListItem.CallGroup ?: return
            holder.bindExpandedState(item.group, item.group.groupKey == expandedGroupKey)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    inner class HeaderVH(private val b: ItemSectionHeaderBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: RecentsListItem.Header) {
            b.tvSectionTitle.text = item.title
            b.tvSectionCount.text = if (item.count > 0) item.count.toString() else ""
            b.tvSectionCount.isVisible = item.count > 0
        }
    }

    inner class CallGroupVH(private val b: ItemCallLogGroupBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(group: GroupedCallLogItem, isExpanded: Boolean) {
            val ctx = b.root.context
            val onSurface = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnSurface)
            val onSurfaceVariant = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val colorError = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorError)
            val colorErrorContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorErrorContainer)
            val colorOnErrorContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnErrorContainer)
            val colorPrimary = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorPrimary)
            val colorPrimaryContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorPrimaryContainer)
            val colorOnPrimaryContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnPrimaryContainer)
            val colorSurfaceContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorSurfaceContainer)
            val colorSuccess = ThemeManager.resolveColor(ctx, R.attr.sgSuccess)
            val colorSuccessContainer = ThemeManager.resolveColor(ctx, R.attr.sgSuccessContainer)
            val colorOnSuccessContainer = ThemeManager.resolveColor(ctx, R.attr.sgOnSuccessContainer)
            val colorWarningContainer = ThemeManager.resolveColor(ctx, R.attr.sgWarningContainer)

            // Subtle alert styling for known scam/blocked callers
            if (group.isScamAlert) {
                b.cardCallGroup.strokeColor = colorErrorContainer
                b.tvAvatarInitial.text = ""
                b.tvAvatarInitial.background = ThemeManager.circleDrawable(ctx, colorErrorContainer)
                b.ivAvatarShield.isVisible = true
                b.ivAvatarPhoto.isVisible = false
            } else {
                val outlineVariant = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOutlineVariant)
                b.cardCallGroup.strokeColor = outlineVariant
                val colors = ThemeManager.avatarColors(ctx, group.displayName)
                val initial = group.displayName.trim()
                    .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
                b.tvAvatarInitial.text = initial
                b.tvAvatarInitial.setTextColor(colors.fgColor)
                b.tvAvatarInitial.background = ThemeManager.circleDrawable(ctx, colors.bgColor)
                b.ivAvatarShield.isVisible = false
                ContactPhotoLoader.loadAvatar(
                    context = ctx,
                    scope = imageScope,
                    photoImageView = b.ivAvatarPhoto,
                    fallbackView = b.tvAvatarInitial,
                    photoUri = group.photoUri,
                    phoneNumber = group.primaryNumber
                )
            }

            // Line 1: Name + (N) + Compact Status Pill
            b.tvCallerName.text = group.displayName
            val isNegative = group.latestDirection.isNegative()
            b.tvCallerName.setTextColor(
                when {
                    group.isScamAlert || group.isUnreadMissed -> colorError
                    else -> onSurface
                }
            )
            b.tvCallerName.setTypeface(null, if (group.isUnreadMissed) Typeface.BOLD else Typeface.NORMAL)
            b.tvCallerName.fontFeatureSettings = "tnum"

            if (group.callCount > 1) {
                b.tvCallCount.isVisible = true
                b.tvCallCount.text = "(${group.callCount})"
                b.tvCallCount.setTextColor(if (isNegative) colorError else onSurfaceVariant)
            } else {
                b.tvCallCount.isVisible = false
            }

            b.ivFavoriteStar.isVisible = group.isFavorite && !group.isScamAlert

            // Status pill priority: Blocked > Spam > Rec > Verified (known business safe)
            when {
                group.isBlocked -> {
                    b.tvStatusBadge.isVisible = true
                    b.tvStatusBadge.text = "Blocked"
                    b.tvStatusBadge.setTextColor(colorOnErrorContainer)
                    b.tvStatusBadge.background = ThemeManager.roundedDrawable(ctx, colorErrorContainer, 999)
                }
                group.isScamAlert -> {
                    b.tvStatusBadge.isVisible = true
                    b.tvStatusBadge.text = "Spam"
                    b.tvStatusBadge.setTextColor(colorOnErrorContainer)
                    b.tvStatusBadge.background = ThemeManager.roundedDrawable(ctx, colorErrorContainer, 999)
                }
                group.hasRecording -> {
                    b.tvStatusBadge.isVisible = true
                    b.tvStatusBadge.text = "Rec"
                    b.tvStatusBadge.setTextColor(colorOnPrimaryContainer)
                    b.tvStatusBadge.background = ThemeManager.roundedDrawable(ctx, colorPrimaryContainer, 999)
                }
                !group.isKnownContact && group.reputation.identifiedName != "Unknown" -> {
                    b.tvStatusBadge.isVisible = true
                    b.tvStatusBadge.text = "Verified"
                    b.tvStatusBadge.setTextColor(colorOnSuccessContainer)
                    b.tvStatusBadge.background = ThemeManager.roundedDrawable(ctx, colorSuccessContainer, 999)
                }
                else -> {
                    b.tvStatusBadge.isVisible = false
                }
            }

            // Line 2: Direction Icon + Label + Non-Ellipsized Time + Optional Duration
            val dirIconRes = when (group.latestDirection) {
                CallDirection.INCOMING -> R.drawable.ic_call_incoming
                CallDirection.OUTGOING -> R.drawable.ic_call_outgoing
                CallDirection.MISSED -> R.drawable.ic_call_missed
                CallDirection.DECLINED -> R.drawable.ic_call_declined
                CallDirection.BLOCKED -> R.drawable.ic_call_blocked
                CallDirection.UNKNOWN -> R.drawable.ic_call
            }
            val dirTint = when {
                isNegative -> colorError
                group.latestDirection == CallDirection.OUTGOING -> colorPrimary
                group.latestDirection == CallDirection.INCOMING -> colorSuccess
                else -> onSurfaceVariant
            }
            b.ivDirectionIcon.setImageResource(dirIconRes)
            b.ivDirectionIcon.imageTintList = ColorStateList.valueOf(dirTint)

            val metaLabel = when {
                group.isBlocked -> "Blocked"
                isNegative -> group.latestDirection.label()
                group.isKnownContact -> "Mobile"
                else -> group.latestDirection.label()
            }
            b.tvCallTypeLabel.text = metaLabel
            b.tvCallTypeLabel.setTextColor(if (isNegative) colorError else onSurfaceVariant)

            b.tvCallTime.text = CallLogGrouper.formatTimeForSection(ctx, group.latestTimestampMs, group.sectionLabel)
            b.tvCallTime.setTextColor(if (isNegative) colorError else onSurfaceVariant)

            val formattedDur = ThemeManager.formatDuration(group.latestDurationSec)
            if (formattedDur.isNotEmpty()) {
                b.tvCallDuration.isVisible = true
                b.tvCallDuration.text = " • $formattedDur"
            } else {
                b.tvCallDuration.isVisible = false
            }

            b.layoutUnknownHint.background = ThemeManager.roundedDrawable(ctx, colorWarningContainer, 999)

            // Tonal quick call icon button
            b.btnQuickCall.background = ThemeManager.circleDrawable(ctx, colorSurfaceContainer)
            b.btnQuickCall.imageTintList = ColorStateList.valueOf(colorPrimary)
            b.btnQuickCall.setOnClickListener { onCallClick(group.primaryNumber) }

            // Expandable action drawer content
            b.tvActionHistoryLabel.text = if (group.callCount > 1) {
                "History (${group.callCount})"
            } else {
                "History"
            }

            if (group.isKnownContact) {
                b.ivActionShieldIcon.setImageResource(R.drawable.ic_info)
                b.ivActionShieldIcon.imageTintList = ColorStateList.valueOf(colorPrimary)
                b.tvActionShieldLabel.text = "Contact Info"
            } else if (group.isBlocked) {
                b.ivActionShieldIcon.setImageResource(R.drawable.ic_shield_check)
                b.ivActionShieldIcon.imageTintList = ColorStateList.valueOf(colorSuccess)
                b.tvActionShieldLabel.text = "Unblock"
            } else {
                b.ivActionShieldIcon.setImageResource(R.drawable.ic_shield_alert)
                b.ivActionShieldIcon.imageTintList = ColorStateList.valueOf(colorError)
                b.tvActionShieldLabel.text = "Block / Report"
            }

            b.actionCall.setOnClickListener { onCallClick(group.primaryNumber) }
            b.actionMessage.setOnClickListener { onMessageClick(group.primaryNumber) }
            b.actionHistory.setOnClickListener { onHistoryClick(group) }
            b.actionShield.setOnClickListener { onShieldActionClick(group) }

            b.cardCallGroup.setOnClickListener { toggleExpanded(group.groupKey) }
            b.cardCallGroup.setOnLongClickListener {
                onLongClick(group.primaryNumber, group.displayName)
                true
            }

            bindExpandedState(group, isExpanded)
        }

        fun bindExpandedState(group: GroupedCallLogItem, isExpanded: Boolean) {
            b.layoutExpandedActions.isVisible = isExpanded
            val showUnknownHint = !isExpanded && !group.isKnownContact && !group.isScamAlert &&
                group.reputation.identifiedName == "Unknown"
            b.layoutUnknownHint.isVisible = showUnknownHint
        }
    }

    inner class RecordingVH(private val b: ItemRecordingBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(rec: CallRecordingItem) {
            val ctx = b.root.context
            val errContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorErrorContainer)
            val surfaceContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorSurfaceContainer)
            b.frameRecIcon.background = ThemeManager.circleDrawable(ctx, errContainer)
            b.btnPlayRecording.background = ThemeManager.circleDrawable(ctx, surfaceContainer)

            b.tvRecCallerName.text = rec.callerName
            val durStr = ThemeManager.formatDuration(rec.durationSec).ifEmpty { "1s" }
            val timeStr = CallLogGrouper.formatFullTimestamp(ctx, rec.timestampMs)
            b.tvRecMeta.text = "$durStr • $timeStr"

            b.root.setOnClickListener { onRecordingClick(rec) }
            b.btnPlayRecording.setOnClickListener { onRecordingClick(rec) }
        }
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_CALL_GROUP = 1
        private const val VIEW_TYPE_RECORDING = 2
        private const val PAYLOAD_EXPAND = "payload_expand"

        private val DiffCallback = object : DiffUtil.ItemCallback<RecentsListItem>() {
            override fun areItemsTheSame(oldItem: RecentsListItem, newItem: RecentsListItem): Boolean {
                return when {
                    oldItem is RecentsListItem.Header && newItem is RecentsListItem.Header ->
                        oldItem.title == newItem.title
                    oldItem is RecentsListItem.CallGroup && newItem is RecentsListItem.CallGroup ->
                        oldItem.group.groupKey == newItem.group.groupKey
                    oldItem is RecentsListItem.RecordingEntry && newItem is RecentsListItem.RecordingEntry ->
                        oldItem.recording.id == newItem.recording.id
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItem: RecentsListItem, newItem: RecentsListItem): Boolean {
                return oldItem == newItem
            }
        }
    }
}
