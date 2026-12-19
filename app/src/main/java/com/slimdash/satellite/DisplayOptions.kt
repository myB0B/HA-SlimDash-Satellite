package com.slimdash.satellite

import android.app.Activity
import android.content.pm.ActivityInfo

/** Screen rotation and page zoom, set from Home Assistant or the local menu. */
object DisplayOptions {
    class Rotation(val key: String, val haLabel: String, val label: Int, val android: Int)

    val ROTATIONS = listOf(
        Rotation("system", "Follow Android", R.string.rotation_system, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
        Rotation("auto", "Auto-rotate", R.string.rotation_auto, ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR),
        Rotation("portrait", "Portrait", R.string.rotation_portrait, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
        Rotation("landscape", "Landscape", R.string.rotation_landscape, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
        Rotation("portrait_reverse", "Portrait (upside down)", R.string.rotation_portrait_reverse,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT),
        Rotation("landscape_reverse", "Landscape (upside down)", R.string.rotation_landscape_reverse,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
    )

    /** Choices offered in the local menu; Home Assistant accepts any value in 5 % steps. */
    val ZOOMS = listOf(50, 75, 90, 100, 110, 125, 150, 175, 200)
    const val ZOOM_MIN = 50
    const val ZOOM_MAX = 200

    fun rotation(settings: Settings) = ROTATIONS.firstOrNull { it.key == settings.rotation } ?: ROTATIONS[0]

    fun applyRotation(activity: Activity, settings: Settings) {
        val wanted = rotation(settings).android
        if (activity.requestedOrientation != wanted) activity.requestedOrientation = wanted
    }

    /**
     * Zoom through the page's viewport: the page is laid out on (view width / scale) and shown at that scale, so the
     * whole dashboard grows or shrinks and stays the width of the screen. The width is given (old WebViews do not
     * derive it from the scale), so it is set again when the view changes size. The page's own viewport is kept to
     * go back to 100 %.
     */
    fun zoomScript(percent: Int, viewWidthCss: Float): String {
        val z = percent / 100.0
        val w = Math.round(viewWidthCss / z)
        return """(function(z){
            var m=document.querySelector('meta[name=viewport]');
            if(!m){m=document.createElement('meta');m.name='viewport';
              m.setAttribute('data-sd-orig','width=device-width, initial-scale=1');
              (document.head||document.documentElement).appendChild(m);}
            var o=m.getAttribute('data-sd-orig');
            if(o===null){o=m.content;m.setAttribute('data-sd-orig',o);}
            var c=z==1?o:'width=$w, initial-scale='+z+', minimum-scale='+z+', maximum-scale='+z+', user-scalable=no';
            if(z!=1&&/viewport-fit\s*=\s*cover/.test(o))c+=', viewport-fit=cover';
            if(m.content!=c)m.content=c;
        })($z);"""
    }
}
