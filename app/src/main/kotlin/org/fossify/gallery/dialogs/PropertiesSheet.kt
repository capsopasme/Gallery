package org.fossify.gallery.dialogs

import android.app.Activity
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.exifinterface.media.ExifInterface
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.fossify.commons.extensions.formatAsResolution
import org.fossify.commons.extensions.formatDate
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getExifCameraModel
import org.fossify.commons.extensions.getExifDateTaken
import org.fossify.commons.extensions.getExifProperties
import org.fossify.commons.extensions.getFilenameFromPath
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.getResolution
import org.fossify.commons.helpers.ensureBackgroundThread
import java.io.File

/**
 * fork: file properties shown as a bottom sheet when swiping up on a photo.
 * Everything that touches the disk (size, resolution, EXIF) is read off the main thread, so opening it on a
 * large HEIC never stutters; nothing is fetched from the network (GPS is shown as plain coordinates).
 */
class PropertiesSheet(private val activity: Activity, private val path: String) {
    private val dialog = BottomSheetDialog(activity)
    private val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val textColor = activity.getProperTextColor()
    private val accentColor = activity.getProperPrimaryColor()

    init {
        val padding = dp(20)
        val scroll = ScrollView(activity).apply {
            setPadding(padding, dp(12), padding, padding)
            addView(rows, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundColor(activity.getProperBackgroundColor())
        }

        addRow(org.fossify.commons.R.string.name, path.getFilenameFromPath())
        addRow(org.fossify.commons.R.string.path, path.getParentPath())
        dialog.setContentView(scroll)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
        loadDetails()
    }

    private fun loadDetails() {
        ensureBackgroundThread {
            val details = ArrayList<Pair<Int, String>>()
            val file = File(path)
            details.add(org.fossify.commons.R.string.size to file.length().formatSize())
            activity.getResolution(path)?.let { details.add(org.fossify.commons.R.string.resolution to it.formatAsResolution()) }

            val exif = try {
                ExifInterface(path)
            } catch (e: Exception) {
                null
            }

            exif?.getExifDateTaken(activity)?.takeIf { it.isNotEmpty() }?.let { details.add(org.fossify.commons.R.string.date_taken to it) }
            details.add(org.fossify.commons.R.string.last_modified to file.lastModified().formatDate(activity))
            exif?.getExifCameraModel()?.takeIf { it.isNotEmpty() }?.let { details.add(org.fossify.commons.R.string.camera to it) }
            exif?.getExifProperties()?.takeIf { it.isNotEmpty() }?.let { details.add(org.fossify.commons.R.string.exif to it.trim()) }

            val latLon = FloatArray(2)
            if (exif?.getLatLong(latLon) == true) {
                details.add(org.fossify.commons.R.string.gps_coordinates to "${latLon[0]}, ${latLon[1]}")
                val altitude = exif.getAltitude(0.0)
                if (altitude != 0.0) {
                    details.add(org.fossify.commons.R.string.altitude to "${altitude}m")
                }
            }

            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                    details.forEach { addRow(it.first, it.second) }
                }
            }
        }
    }

    private fun addRow(labelId: Int, value: String) {
        rows.addView(TextView(activity).apply {
            text = activity.getString(labelId)
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, 0)
        })
        rows.addView(TextView(activity).apply {
            text = value
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextIsSelectable(true)
            gravity = Gravity.START
        })
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
