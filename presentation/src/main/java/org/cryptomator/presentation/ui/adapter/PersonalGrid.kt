package org.cryptomator.presentation.ui.adapter

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.cryptomator.presentation.databinding.ItemBrowseFilesNodeBinding
import org.cryptomator.presentation.docprovider.personalIsVideoName
import org.cryptomator.presentation.model.CloudFileModel
import org.cryptomator.presentation.model.CloudNodeModel
import org.cryptomator.util.file.MimeTypes

/*
 * Personal build: photos and videos in a folder are shown as a grid of square tiles, like a gallery. Folders and other
 * files keep their usual full-width rows, so a folder without photos looks as before.
 *
 * A tile is the usual row restyled once when it is created (see personalMakeTile), with its own view type so that rows
 * and tiles are never recycled into each other. Everything the row does keeps working on a tile: tap, long press to
 * select (the check box shows in the corner), and the menu (the small button in the corner).
 */

const val PERSONAL_PHOTO_TILE = 0x7e110
const val PERSONAL_VIDEO_TILE = 0x7e111

private const val MIN_TILE_DP = 120
private const val MIN_COLUMNS = 3

/**
 * The view type of [node]: a photo or video tile, or 0 for the usual row (the adapter's default view type).
 */
fun personalTileType(node: CloudNodeModel<*>?, mimeTypes: MimeTypes): Int {
	val name = (node as? CloudFileModel)?.name ?: return 0
	return when {
		personalIsVideoName(name, mimeTypes) -> PERSONAL_VIDEO_TILE
		mimeTypes.isImage(name) -> PERSONAL_PHOTO_TILE
		else -> 0
	}
}

fun personalIsTile(viewType: Int): Boolean = viewType == PERSONAL_PHOTO_TILE || viewType == PERSONAL_VIDEO_TILE

/**
 * How many tiles fit in a row [widthDp] wide: at least three, more on wide screens.
 */
fun personalColumns(widthDp: Float): Int = maxOf(MIN_COLUMNS, (widthDp / MIN_TILE_DP).toInt())

/**
 * The layout of the file list: tiles side by side, everything else across the whole width.
 */
fun personalGridLayoutManager(context: Context, adapter: RecyclerView.Adapter<*>): GridLayoutManager {
	val metrics = context.resources.displayMetrics
	val columns = personalColumns(metrics.widthPixels / metrics.density)
	return GridLayoutManager(context, columns).apply {
		spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
			override fun getSpanSize(position: Int): Int {
				val tile = position in 0 until adapter.itemCount && personalIsTile(adapter.getItemViewType(position))
				return if (tile) 1 else columns
			}
		}
	}
}

/**
 * Restyles a newly made row as a square tile if [viewType] is one, and the list is a grid. Otherwise it stays a row.
 */
fun personalMakeTile(binding: ItemBrowseFilesNodeBinding, parent: ViewGroup?, viewType: Int) {
	if (!personalIsTile(viewType)) return
	val list = parent as? RecyclerView ?: return
	val columns = (list.layoutManager as? GridLayoutManager)?.spanCount ?: return
	val root = binding.root
	val metrics = root.resources.displayMetrics
	fun dp(value: Int) = (value * metrics.density).toInt()

	val width = (list.width - list.paddingLeft - list.paddingRight).takeIf { it > 0 } ?: metrics.widthPixels
	root.layoutParams = (root.layoutParams ?: RecyclerView.LayoutParams(MATCH_PARENT, 0)).apply { height = width / columns }

	// the name, details and divider take no room; the row's states still switch them, unseen
	binding.llCloudFolderContent.root.layoutParams = RelativeLayout.LayoutParams(0, 0)
	binding.llCloudFileContent.root.layoutParams = RelativeLayout.LayoutParams(0, 0)
	for (i in 0 until root.childCount) {
		(root.getChildAt(i) as? TextView)?.visibility = View.GONE
	}

	val image = binding.cloudNodeImage
	image.layoutParams = RelativeLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) }
	image.setBackgroundColor(0x1F808080)
	fitWhileAttached(root, image, dp(28))

	binding.controls.layoutParams = RelativeLayout.LayoutParams(dp(32), dp(32)).apply {
		addRule(RelativeLayout.ALIGN_PARENT_TOP)
		addRule(RelativeLayout.ALIGN_PARENT_END)
		setMargins(0, dp(4), dp(4), 0)
	}
	binding.settings.setPadding(dp(4), dp(4), dp(4), dp(4))
	binding.settings.setColorFilter(Color.WHITE)
	binding.settings.background = badge()
	binding.itemCheckBox.background = badge()

	if (viewType == PERSONAL_VIDEO_TILE) {
		val play = ImageView(root.context).apply {
			setImageResource(android.R.drawable.ic_media_play)
			background = badge()
			setPadding(dp(2), dp(2), dp(2), dp(2))
		}
		root.addView(play, RelativeLayout.LayoutParams(dp(28), dp(28)).apply {
			addRule(RelativeLayout.ALIGN_PARENT_START)
			addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
			setMargins(dp(6), 0, 0, dp(6))
		})
	}
}

private fun badge() = GradientDrawable().apply {
	shape = GradientDrawable.OVAL
	setColor(0x66000000)
}

/**
 * A thumbnail fills its tile; the file icon shown until there is one stays icon-sized in the middle. The row's code sets
 * either at any time, so the tile checks before each draw.
 */
private fun fitWhileAttached(root: View, image: ImageView, iconPadding: Int) {
	val fit = ViewTreeObserver.OnPreDrawListener {
		val photo = image.drawable is BitmapDrawable
		val scale = if (photo) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.CENTER_INSIDE
		if (image.scaleType == scale) return@OnPreDrawListener true
		image.scaleType = scale
		val padding = if (photo) 0 else iconPadding
		image.setPadding(padding, padding, padding, padding)
		false // draw again with the new fit
	}
	root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
		override fun onViewAttachedToWindow(v: View) = v.viewTreeObserver.addOnPreDrawListener(fit)
		override fun onViewDetachedFromWindow(v: View) = v.viewTreeObserver.removeOnPreDrawListener(fit)
	})
}
