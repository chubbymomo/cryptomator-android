package org.cryptomator.presentation.ui.fragment

import android.content.ActivityNotFoundException
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import androidx.fragment.app.Fragment
import org.cryptomator.data.documents.ThumbnailCipher
import org.cryptomator.presentation.docprovider.personalIsVideoName
import org.cryptomator.presentation.docprovider.personalStreamIntent
import org.cryptomator.presentation.model.CloudFileModel
import org.cryptomator.presentation.model.ImagePreviewFile
import org.cryptomator.util.file.MimeTypeMap
import org.cryptomator.util.file.MimeTypes
import kotlin.concurrent.thread

/**
 * Personal build: a video's page in the photo viewer, so swiping through a folder shows its videos between the
 * photos, like a gallery. It shows the video's thumbnail with a play button; a tap plays it in the video app, streamed
 * (see personalStreamIntent). Nothing is downloaded while swiping past it.
 */
class PersonalVideoPageFragment : Fragment() {

	private val file: ImagePreviewFile?
		get() = requireArguments().getParcelable(ARG_FILE)

	override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
		val context = requireContext()
		val density = resources.displayMetrics.density
		val poster = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
		val play = ImageView(context).apply {
			setImageResource(android.R.drawable.ic_media_play)
			scaleType = ImageView.ScaleType.FIT_CENTER
			setBackgroundColor(0x66000000)
			val pad = (16 * density).toInt()
			setPadding(pad, pad, pad, pad)
		}
		val root = FrameLayout(context).apply {
			setBackgroundColor(Color.BLACK)
			addView(poster, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
			val size = (96 * density).toInt()
			addView(play, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
			setOnClickListener { play() }
		}
		file?.cloudFileModel?.thumbnail?.let { thumbnail ->
			thread(name = "PersonalVideoPoster") {
				val jpeg = ThumbnailCipher.read(thumbnail) ?: return@thread
				val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@thread
				poster.post { poster.setImageBitmap(bitmap) }
			}
		}
		return root
	}

	private fun play() {
		val model = file?.cloudFileModel ?: return
		val intent = personalStreamIntent(model, MimeTypes(MimeTypeMap()))
		if (intent == null) {
			Toast.makeText(requireContext(), "Open this video from the folder list", Toast.LENGTH_SHORT).show()
			return
		}
		try {
			startActivity(intent)
		} catch (e: ActivityNotFoundException) {
			Toast.makeText(requireContext(), "No app to play this video", Toast.LENGTH_SHORT).show()
		}
	}

	companion object {

		private const val ARG_FILE = "personalVideoFile"

		private val mimeTypes by lazy { MimeTypes(MimeTypeMap()) }

		/**
		 * Whether [file] belongs in the photo viewer as a video page.
		 */
		fun isVideo(file: CloudFileModel): Boolean = personalIsVideoName(file.name, mimeTypes)

		/**
		 * A video page for [file], or null if it isn't a video, so the viewer makes its usual image page.
		 */
		fun pageFor(file: ImagePreviewFile): Fragment? {
			if (!isVideo(file.cloudFileModel)) return null
			return PersonalVideoPageFragment().apply { arguments = Bundle().apply { putParcelable(ARG_FILE, file) } }
		}
	}
}
