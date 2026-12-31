package com.example.scamguard

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.provider.ContactsContract
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * Leak-safe asynchronous contact thumbnail loader backed by a bounded 6 MB LRU cache.
 * Holds zero references to Activities, Fragments, or Views.
 */
object ContactPhotoLoader {

    private const val MAX_CACHE_BYTES = 6 * 1024 * 1024 // 6 MB cap for lean 6 GB devices
    private const val TARGET_PX = 160

    private val bitmapCache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val missingCache = LruCache<String, Boolean>(256)

    fun loadAvatar(
        context: Context,
        scope: CoroutineScope,
        photoImageView: ImageView,
        fallbackView: View,
        photoUri: String?,
        phoneNumber: String?
    ) {
        val appCtx = context.applicationContext
        val cacheKey = buildKey(photoUri, phoneNumber)
        photoImageView.tag = cacheKey

        if (cacheKey == null || missingCache.get(cacheKey) == true) {
            photoImageView.setImageDrawable(null)
            photoImageView.visibility = View.GONE
            fallbackView.visibility = View.VISIBLE
            return
        }

        bitmapCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) {
                photoImageView.setImageBitmap(cached)
                photoImageView.visibility = View.VISIBLE
                fallbackView.visibility = View.GONE
                return
            }
        }

        // Show tonal fallback immediately while loading off the main thread.
        photoImageView.setImageDrawable(null)
        photoImageView.visibility = View.GONE
        fallbackView.visibility = View.VISIBLE

        val imageRef = WeakReference(photoImageView)
        val fallbackRef = WeakReference(fallbackView)

        scope.launch(Dispatchers.IO) {
            val loaded = decodeCircularPhoto(appCtx, photoUri, phoneNumber)
            if (loaded != null) {
                bitmapCache.put(cacheKey, loaded)
            } else {
                missingCache.put(cacheKey, true)
            }

            withContext(Dispatchers.Main.immediate) {
                val iv = imageRef.get() ?: return@withContext
                val fb = fallbackRef.get() ?: return@withContext
                if (iv.tag != cacheKey) return@withContext
                if (loaded != null && !loaded.isRecycled) {
                    iv.setImageBitmap(loaded)
                    iv.visibility = View.VISIBLE
                    fb.visibility = View.GONE
                } else {
                    iv.setImageDrawable(null)
                    iv.visibility = View.GONE
                    fb.visibility = View.VISIBLE
                }
            }
        }
    }

    fun clearCache() {
        bitmapCache.evictAll()
        missingCache.evictAll()
    }

    private fun buildKey(photoUri: String?, phoneNumber: String?): String? {
        if (!photoUri.isNullOrBlank()) return "uri:$photoUri"
        val norm = phoneNumber?.let { ScamIntelligenceRepo.normalizeNumber(it) }.orEmpty()
        if (norm.length >= 3) return "num:$norm"
        return null
    }

    private fun decodeCircularPhoto(
        appCtx: Context,
        explicitUri: String?,
        phoneNumber: String?
    ): Bitmap? {
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val resolvedUri = explicitUri?.takeIf { it.isNotBlank() }?.toUri()
            ?: lookupThumbnailUri(appCtx, phoneNumber)
            ?: return null

        val rawBitmap = decodeScaledBitmap(appCtx, resolvedUri) ?: return null
        val circular = toCircularBitmap(rawBitmap)
        if (circular !== rawBitmap) {
            rawBitmap.recycle()
        }
        return circular
    }

    private fun lookupThumbnailUri(appCtx: Context, phoneNumber: String?): Uri? {
        val raw = phoneNumber?.trim().orEmpty()
        if (raw.length < 3) return null
        return runCatching {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(raw)
            )
            appCtx.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }?.toUri()
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun decodeScaledBitmap(appCtx: Context, uri: Uri): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            appCtx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample > TARGET_PX * 2 && bounds.outHeight / sample > TARGET_PX * 2) {
                sample *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            appCtx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        }.getOrNull()
    }

    private fun toCircularBitmap(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height).coerceAtMost(TARGET_PX)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        canvas.drawOval(rect, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)

        val srcSize = minOf(source.width, source.height)
        val srcLeft = (source.width - srcSize) / 2
        val srcTop = (source.height - srcSize) / 2
        val srcRect = Rect(srcLeft, srcTop, srcLeft + srcSize, srcTop + srcSize)
        canvas.drawBitmap(source, srcRect, rect, paint)
        return output
    }
}
