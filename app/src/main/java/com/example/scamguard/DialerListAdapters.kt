package com.example.scamguard

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.scamguard.asr.AsrSessionManager
import com.example.scamguard.databinding.ItemCallHistoryEntryBinding
import com.example.scamguard.databinding.ItemContactBinding
import com.example.scamguard.databinding.ItemFavoriteBinding
import com.example.scamguard.databinding.ItemManageFavoriteBinding
import com.example.scamguard.databinding.ItemSectionHeaderBinding
import com.example.scamguard.databinding.ItemShieldNumberBinding
import com.example.scamguard.databinding.ItemT9MatchBinding
import com.example.scamguard.databinding.ItemTranscriptLineBinding
import kotlinx.coroutines.CoroutineScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ShieldNumberRow(
    val number: String,
    val reputation: CallerReputation
)

data class ManageFavoriteRow(
    val name: String,
    val number: String,
    val normalizedNumber: String,
    val photoUri: String?,
    val isFavorite: Boolean
)

/** Alphabetical Contacts RecyclerView adapter with real photos and tonal fallback avatars. */
class ContactsAdapter(
    private val imageScope: CoroutineScope,
    private val onCallClick: (String) -> Unit,
    private val onItemClick: (ContactRowModel) -> Unit
) : ListAdapter<ContactsListItem, RecyclerView.ViewHolder>(DiffCallback) {

    override fun getItemViewType(position: Int): Int =
        if (getItem(position) is ContactsListItem.Header) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            HeaderVH(ItemSectionHeaderBinding.inflate(inflater, parent, false))
        } else {
            ContactVH(ItemContactBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ContactsListItem.Header -> (holder as HeaderVH).bind(item.title)
            is ContactsListItem.Contact -> (holder as ContactVH).bind(item.model)
        }
    }

    inner class HeaderVH(private val b: ItemSectionHeaderBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(title: String) {
            b.tvSectionTitle.text = title
            b.tvSectionCount.isVisible = false
        }
    }

    inner class ContactVH(private val b: ItemContactBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(model: ContactRowModel) {
            val ctx = b.root.context
            val colors = ThemeManager.avatarColors(ctx, model.name)
            val initial = model.name.trim()
                .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
            b.tvContactInitial.text = initial
            b.tvContactInitial.setTextColor(colors.fgColor)
            b.tvContactInitial.background = ThemeManager.circleDrawable(ctx, colors.bgColor)

            ContactPhotoLoader.loadAvatar(
                context = ctx,
                scope = imageScope,
                photoImageView = b.ivContactPhoto,
                fallbackView = b.tvContactInitial,
                photoUri = model.photoUri,
                phoneNumber = model.number
            )

            b.tvContactName.text = model.name
            b.tvContactPhone.text = CallLogGrouper.formatPhoneDisplay(model.number)
            b.ivContactStar.isVisible = model.isFavorite

            val surfaceContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorSurfaceContainer)
            val primary = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorPrimary)
            b.btnContactCall.background = ThemeManager.circleDrawable(ctx, surfaceContainer)
            b.btnContactCall.imageTintList = ColorStateList.valueOf(primary)

            b.btnContactCall.setOnClickListener { onCallClick(model.number) }
            b.root.setOnClickListener { onItemClick(model) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<ContactsListItem>() {
            override fun areItemsTheSame(oldItem: ContactsListItem, newItem: ContactsListItem): Boolean =
                when {
                    oldItem is ContactsListItem.Header && newItem is ContactsListItem.Header ->
                        oldItem.title == newItem.title
                    oldItem is ContactsListItem.Contact && newItem is ContactsListItem.Contact ->
                        oldItem.model.normalizedNumber == newItem.model.normalizedNumber
                    else -> false
                }

            override fun areContentsTheSame(oldItem: ContactsListItem, newItem: ContactsListItem): Boolean =
                oldItem == newItem
        }
    }
}

/** Horizontal Favorites strip adapter on Recents. */
class FavoritesStripAdapter(
    private val imageScope: CoroutineScope,
    private val onCallClick: (FavoriteContact) -> Unit,
    private val onLongClick: (FavoriteContact) -> Unit
) : ListAdapter<FavoriteContact, FavoritesStripAdapter.FavVH>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FavVH =
        FavVH(ItemFavoriteBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: FavVH, position: Int) = holder.bind(getItem(position))

    inner class FavVH(private val b: ItemFavoriteBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(fav: FavoriteContact) {
            val ctx = b.root.context
            val colors = ThemeManager.avatarColors(ctx, fav.name)
            val initial = fav.name.trim()
                .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
            b.tvFavInitial.text = initial
            b.tvFavInitial.setTextColor(colors.fgColor)
            b.tvFavInitial.background = ThemeManager.circleDrawable(ctx, colors.bgColor)

            ContactPhotoLoader.loadAvatar(
                context = ctx,
                scope = imageScope,
                photoImageView = b.ivFavPhoto,
                fallbackView = b.tvFavInitial,
                photoUri = null,
                phoneNumber = fav.number
            )

            b.tvFavName.text = fav.name
            b.root.setOnClickListener { onCallClick(fav) }
            b.root.setOnLongClickListener {
                onLongClick(fav)
                true
            }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<FavoriteContact>() {
            override fun areItemsTheSame(oldItem: FavoriteContact, newItem: FavoriteContact): Boolean =
                oldItem.normalizedNumber == newItem.normalizedNumber

            override fun areContentsTheSame(oldItem: FavoriteContact, newItem: FavoriteContact): Boolean =
                oldItem == newItem
        }
    }
}

/** Adapter for the searchable Manage Favorites bottom sheet. */
class ManageFavoritesAdapter(
    private val imageScope: CoroutineScope,
    private val onToggleFavorite: (ManageFavoriteRow) -> Unit
) : ListAdapter<ManageFavoriteRow, ManageFavoritesAdapter.VH>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemManageFavoriteBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val b: ItemManageFavoriteBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: ManageFavoriteRow) {
            val ctx = b.root.context
            val colors = ThemeManager.avatarColors(ctx, row.name)
            val initial = row.name.trim()
                .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
            b.tvManageFavInitial.text = initial
            b.tvManageFavInitial.setTextColor(colors.fgColor)
            b.tvManageFavInitial.background = ThemeManager.circleDrawable(ctx, colors.bgColor)

            ContactPhotoLoader.loadAvatar(
                context = ctx,
                scope = imageScope,
                photoImageView = b.ivManageFavPhoto,
                fallbackView = b.tvManageFavInitial,
                photoUri = row.photoUri,
                phoneNumber = row.number
            )

            b.tvManageFavName.text = row.name
            b.tvManageFavNumber.text = CallLogGrouper.formatPhoneDisplay(row.number)

            val starColor = ThemeManager.resolveColor(ctx, R.attr.sgFavoriteStar)
            val variantColor = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val primaryContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorPrimaryContainer)
            val surfaceContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorSurfaceContainer)
            val primary = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorPrimary)
            val outline = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOutlineVariant)

            b.ivManageFavStar.setImageResource(
                if (row.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
            b.ivManageFavStar.imageTintList = ColorStateList.valueOf(if (row.isFavorite) starColor else variantColor)
            b.cardManageFav.setCardBackgroundColor(if (row.isFavorite) primaryContainer else surfaceContainer)
            b.cardManageFav.strokeColor = if (row.isFavorite) primary else outline
            b.root.setOnClickListener { onToggleFavorite(row) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<ManageFavoriteRow>() {
            override fun areItemsTheSame(oldItem: ManageFavoriteRow, newItem: ManageFavoriteRow): Boolean =
                oldItem.normalizedNumber == newItem.normalizedNumber

            override fun areContentsTheSame(oldItem: ManageFavoriteRow, newItem: ManageFavoriteRow): Boolean =
                oldItem == newItem
        }
    }
}

/** Adapter for Flagged & Blocked Numbers in the Scam ID Hub. */
class ShieldDatabaseAdapter(
    private val onItemClick: (ShieldNumberRow) -> Unit
) : ListAdapter<ShieldNumberRow, ShieldDatabaseAdapter.VH>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemShieldNumberBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val b: ItemShieldNumberBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: ShieldNumberRow) {
            val ctx = b.root.context
            val errContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorErrorContainer)
            val onErrContainer = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnErrorContainer)

            b.frameShieldAvatar.background = ThemeManager.circleDrawable(ctx, errContainer)
            b.tvShieldBadge.background = ThemeManager.roundedDrawable(ctx, errContainer, 999)
            b.tvShieldBadge.setTextColor(onErrContainer)

            b.tvShieldName.text = row.reputation.identifiedName
            b.tvShieldMeta.text = "${CallLogGrouper.formatPhoneDisplay(row.number)} • ${row.reputation.category}"
            b.tvShieldBadge.text = if (row.reputation.isBlocked) {
                "BLOCKED"
            } else {
                "${row.reputation.reportCount} reports"
            }
            b.root.setOnClickListener { onItemClick(row) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<ShieldNumberRow>() {
            override fun areItemsTheSame(oldItem: ShieldNumberRow, newItem: ShieldNumberRow): Boolean =
                oldItem.number == newItem.number

            override fun areContentsTheSame(oldItem: ShieldNumberRow, newItem: ShieldNumberRow): Boolean =
                oldItem == newItem
        }
    }
}

/** Adapter for finalized Live Transcriber utterances. */
class TranscriptAdapter : ListAdapter<AsrSessionManager.TranscriptHistoryEntry, TranscriptAdapter.VH>(DiffCallback) {

    private val timeFmt = SimpleDateFormat("h:mm:ss a", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemTranscriptLineBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val b: ItemTranscriptLineBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(line: AsrSessionManager.TranscriptHistoryEntry) {
            val ctx = b.root.context
            val successContainer = ThemeManager.resolveColor(ctx, R.attr.sgSuccessContainer)
            b.tvTranscriptBadge.background = ThemeManager.roundedDrawable(ctx, successContainer, 999)

            val source = if (line.callId == "mic-test") {
                "Mic Test"
            } else {
                line.callId.substringBefore('_').ifBlank { "Live Call" }
            }
            b.tvTranscriptMeta.text = "$source • ${timeFmt.format(Date(line.timestampMs))}"
            b.tvTranscriptText.text = line.text
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<AsrSessionManager.TranscriptHistoryEntry>() {
            override fun areItemsTheSame(
                oldItem: AsrSessionManager.TranscriptHistoryEntry,
                newItem: AsrSessionManager.TranscriptHistoryEntry
            ): Boolean = oldItem.timestampMs == newItem.timestampMs && oldItem.callId == newItem.callId

            override fun areContentsTheSame(
                oldItem: AsrSessionManager.TranscriptHistoryEntry,
                newItem: AsrSessionManager.TranscriptHistoryEntry
            ): Boolean = oldItem == newItem
        }
    }
}

/** Adapter for individual calls inside the Full Call History Bottom Sheet. */
class CallHistoryAdapter(
    private val onPlayRecording: (CallRecordingItem) -> Unit
) : ListAdapter<CallEntry, CallHistoryAdapter.VH>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemCallHistoryEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val b: ItemCallHistoryEntryBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(entry: CallEntry) {
            val ctx = b.root.context
            val isNegative = entry.direction.isNegative()
            val errorColor = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorError)
            val primaryColor = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorPrimary)
            val successColor = ThemeManager.resolveColor(ctx, R.attr.sgSuccess)
            val variantColor = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val onSurface = ThemeManager.resolveColor(ctx, com.google.android.material.R.attr.colorOnSurface)

            val iconRes = when (entry.direction) {
                CallDirection.INCOMING -> R.drawable.ic_call_incoming
                CallDirection.OUTGOING -> R.drawable.ic_call_outgoing
                CallDirection.MISSED -> R.drawable.ic_call_missed
                CallDirection.DECLINED -> R.drawable.ic_call_declined
                CallDirection.BLOCKED -> R.drawable.ic_call_blocked
                CallDirection.UNKNOWN -> R.drawable.ic_call
            }
            val tint = when {
                isNegative -> errorColor
                entry.direction == CallDirection.OUTGOING -> primaryColor
                entry.direction == CallDirection.INCOMING -> successColor
                else -> variantColor
            }
            b.ivHistoryDirIcon.setImageResource(iconRes)
            b.ivHistoryDirIcon.imageTintList = ColorStateList.valueOf(tint)

            b.tvHistoryType.text = "${entry.direction.label()} call"
            b.tvHistoryType.setTextColor(if (isNegative) errorColor else onSurface)
            b.tvHistoryTimestamp.text = CallLogGrouper.formatFullTimestamp(ctx, entry.timestampMs)

            val durStr = ThemeManager.formatDuration(entry.durationSec)
            b.tvHistoryDuration.isVisible = durStr.isNotEmpty()
            b.tvHistoryDuration.text = durStr

            val rec = entry.matchedRecording
            b.btnHistoryPlayRec.isVisible = rec != null
            if (rec != null) {
                b.btnHistoryPlayRec.setOnClickListener { onPlayRecording(rec) }
            }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<CallEntry>() {
            override fun areItemsTheSame(oldItem: CallEntry, newItem: CallEntry): Boolean =
                oldItem.id == newItem.id && oldItem.timestampMs == newItem.timestampMs

            override fun areContentsTheSame(oldItem: CallEntry, newItem: CallEntry): Boolean =
                oldItem == newItem
        }
    }
}

/** Horizontal T9 contact suggestions adapter above the Keypad. */
class T9MatchesAdapter(
    private val imageScope: CoroutineScope,
    private val onMatchClick: (T9ContactMatch) -> Unit
) : ListAdapter<T9ContactMatch, T9MatchesAdapter.VH>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemT9MatchBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    inner class VH(private val b: ItemT9MatchBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(match: T9ContactMatch) {
            val ctx = b.root.context
            val colors = ThemeManager.avatarColors(ctx, match.name)
            val initial = match.name.trim()
                .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
            b.tvT9Initial.text = initial
            b.tvT9Initial.setTextColor(colors.fgColor)
            b.tvT9Initial.background = ThemeManager.circleDrawable(ctx, colors.bgColor)

            ContactPhotoLoader.loadAvatar(
                context = ctx,
                scope = imageScope,
                photoImageView = b.ivT9Photo,
                fallbackView = b.tvT9Initial,
                photoUri = match.photoUri,
                phoneNumber = match.number
            )

            b.tvT9Name.text = match.name
            b.tvT9Number.text = CallLogGrouper.formatPhoneDisplay(match.number)
            b.root.setOnClickListener { onMatchClick(match) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<T9ContactMatch>() {
            override fun areItemsTheSame(oldItem: T9ContactMatch, newItem: T9ContactMatch): Boolean =
                oldItem.normalizedNumber == newItem.normalizedNumber

            override fun areContentsTheSame(oldItem: T9ContactMatch, newItem: T9ContactMatch): Boolean =
                oldItem == newItem
        }
    }
}
