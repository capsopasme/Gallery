package org.fossify.gallery.helpers

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.appcompat.widget.ActionMenuView
import androidx.appcompat.widget.Toolbar
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.fossify.commons.extensions.isExternalStorageManager
import org.fossify.commons.helpers.isRPlus
import org.fossify.gallery.R
import org.fossify.gallery.activities.MediaActivity
import org.fossify.gallery.dialogs.GrantAllFilesDialog
import org.fossify.commons.activities.BaseSimpleActivity

/**
 * fork: access control for the hidden space.
 *
 * - entered by long-pressing the toolbar overflow (three dots) button
 * - fingerprint, with the device PIN/pattern as fallback
 * - locks when the screen turns off or the app stays in the background for a short while;
 *   hidden-space screens finish themselves in onStart when locked
 */
object HiddenSession {
    private const val BACKGROUND_GRACE_MS = 15_000L

    @Volatile
    var isUnlocked = false
        private set

    private var startedActivities = 0
    private var backgroundSince = 0L
    private var screenOffReceiver: BroadcastReceiver? = null

    fun init(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities++
                if (backgroundSince != 0L && SystemClock.elapsedRealtime() - backgroundSince > BACKGROUND_GRACE_MS) {
                    lock(app)
                }
                backgroundSince = 0L
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0 && !activity.isChangingConfigurations) {
                    backgroundSince = SystemClock.elapsedRealtime()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    fun lock(context: Context) {
        isUnlocked = false
        screenOffReceiver?.let {
            try {
                context.applicationContext.unregisterReceiver(it)
            } catch (ignored: Exception) {
            }
        }
        screenOffReceiver = null
    }

    private fun unlock(context: Context) {
        isUnlocked = true
        if (screenOffReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    lock(context)
                }
            }
            ContextCompat.registerReceiver(
                context.applicationContext,
                receiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenOffReceiver = receiver
        }
    }

    /** Hidden-space screens call this in onCreate/onStart; returns false (and finishes) when locked. */
    fun guard(activity: Activity): Boolean {
        if (!isUnlocked) {
            activity.finish()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // keep hidden images out of the recents overview without blocking the user's own screenshots
            activity.setRecentsScreenshotEnabled(false)
        }
        return true
    }

    /** Wires the hidden entry point to the overflow button of [toolbar]. Safe to call repeatedly. */
    fun attachEntry(activity: BaseSimpleActivity, toolbar: Toolbar) {
        attachToOverflow(toolbar, retries = 3) {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            open(activity)
        }
    }

    private fun attachToOverflow(toolbar: Toolbar, retries: Int, onLongClick: (View) -> Unit) {
        toolbar.post {
            val overflow = findOverflowButton(toolbar)
            if (overflow != null) {
                overflow.setOnLongClickListener {
                    onLongClick(it)
                    true
                }
            } else if (retries > 0) {
                toolbar.postDelayed({ attachToOverflow(toolbar, retries - 1, onLongClick) }, 300)
            }
        }
    }

    private fun findOverflowButton(toolbar: Toolbar): View? {
        for (i in 0 until toolbar.childCount) {
            val menuView = toolbar.getChildAt(i) as? ActionMenuView ?: continue
            for (j in 0 until menuView.childCount) {
                val child = menuView.getChildAt(j)
                val params = child.layoutParams as? ActionMenuView.LayoutParams ?: continue
                if (params.isOverflowButton) {
                    return child
                }
            }
        }
        return null
    }

    fun open(activity: BaseSimpleActivity) {
        if (isRPlus() && !isExternalStorageManager()) {
            // hiding works by renaming files in place, which needs "All files access"
            GrantAllFilesDialog(activity)
            return
        }

        authenticate(activity) {
            unlock(activity)
            Intent(activity, MediaActivity::class.java).apply {
                putExtra(DIRECTORY, HIDDEN_SPACE)
                activity.startActivity(this)
            }
        }
    }

    private fun authenticate(activity: FragmentActivity, onSuccess: () -> Unit) {
        val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        } else {
            BIOMETRIC_WEAK
        }

        val manager = BiometricManager.from(activity)
        if (manager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            // no fingerprint and no screen lock configured: nothing to verify against
            onSuccess()
            return
        }

        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onSuccess()
            }
        })

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(activity.getString(R.string.hidden_space))
            .setAllowedAuthenticators(authenticators)
            .apply {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    setNegativeButtonText(activity.getString(org.fossify.commons.R.string.cancel))
                }
            }
            .build()

        prompt.authenticate(info)
    }
}
