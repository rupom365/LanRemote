package dev.rupom.lanremote.host;

import android.os.ParcelFileDescriptor;
import android.view.Surface;

/** What the app may ask of the helper that runs with Android's debugging permissions. */
interface IPilot {
    /** Install time of the APK the helper was started from. It changes with every update. */
    long version() = 1;
    /** Mirrors the main display into the surface. Repeated calls change the size or the surface. */
    boolean show(in Surface surface, int width, int height) = 2;
    void hide() = 3;
    /** False on phones that forbid injection, such as Xiaomi without "USB debugging (Security settings)". */
    boolean canInject() = 4;
    /** One complete MotionEvent. The action includes the pointer index. */
    oneway void touch(int action, long downTime, in int[] ids, in float[] x, in float[] y) = 5;
    oneway void key(int code, int meta) = 6;
    oneway void text(String value) = 7;
    oneway void notifications() = 8;
    /** Turns the phone's own panel off or on while the picture keeps streaming. */
    boolean panel(boolean on) = 9;
    /** Starts the helper of an updated APK and ends this one. */
    oneway void replace() = 10;
    oneway void quit() = 11;
    /**
     * What a click at this point would meet: "text", "click", "slide" with the item's outline, or "" for nothing.
     * No text or other content of the screen is returned.
     */
    String under(int x, int y) = 12;
    /** Keeps the screen from turning off by itself. Battery managers do not restrict the helper as they may the app. */
    oneway void awake(boolean on) = 13;
    /**
     * The phone's sound as 48 kHz 16-bit stereo PCM, through the returned pipe. 1: only for the computer, the phone stays
     * silent (Android 11). 2: the phone keeps playing (Android 13). 0 stops. Null when it cannot be captured.
     */
    ParcelFileDescriptor sound(int mode) = 14;
}
