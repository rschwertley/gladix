package dev.brahmkshatriya.echo.cast

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider

/**
 * Cast framework configuration. INSTANTIATED BY REFLECTION from the manifest's
 * `com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME` meta-data, never by us.
 *
 * ⚠⚠ THAT REFLECTION IS WHY proguard-rules.pro KEEPS THIS CLASS, AND WHY THE KEEP IS
 * ANCHORED IN verifyExtensionAbi. AGP generates keep rules from manifest `android:name` attributes;
 * a meta-data `android:value` is JUST A STRING, so R8 has no reason to believe this class is reachable
 * and would rename or remove it. The failure would be release-only and invisible in debug - the exact
 * shape the 2026-09 ConsecutiveSkip split hit - so it is pinned by a keep rule plus an anchor that
 * fails the build if R8 renames it anyway.
 *
 * DEFAULT MEDIA RECEIVER, deliberately: it needs no Cast developer registration and no custom receiver
 * to host. What it costs is stated here so it is not rediscovered later - it cannot apply custom HTTP
 * headers to a media URL, and its codec support varies by Chromecast generation (FLAC in particular).
 * Both are the reasons the serving layer exists at all, rather than passing extension URLs straight
 * through.
 */
class CastOptionsProvider : OptionsProvider {

    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        // [2026-12-19] Lists the phone and Bluetooth in the Output Switcher during a cast, so it can be moved back;
        // handled by CastSessionController's transferCallback. setShowSystemOutputSwitcherOnCastIconClick stays at its
        // default (false, decoded from cast-framework 23.0.0), which keeps our Cast button on our filtered chooser.
        .setRemoteToLocalEnabled(true)
        // [2026-12-21] Ending a cast from Gladix also closes the app on the TV. The default is false (cast-framework 23.0.0),
        // so the receiver could stay open with our song loaded and be started again from outside Gladix.
        .setStopReceiverApplicationWhenEndingSession(true)
        // [2026-12-21] setResumeSavedSession and setEnableReconnectionService stay at Google's defaults, both true (cast-framework
        // 23.0.0): Google's sender checklist requires rejoining a cast after an implicit disconnect. They were set to false
        // earlier the same day, never released, because a rejoin loaded the song again. A rejoin is safe now because it loads
        // nothing: it takes over what the TV is playing or ends the cast (CastSessionController.onCastResumed).
        // [CORRECTED 2026-12-22] With these on, a cast the user starts after Gladix was killed also arrives as a resume. That one
        // loads the current song, and is told apart by the user having just picked a device (CastSelection). Same place.
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
