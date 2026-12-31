package com.google.android.wearable.compat;

import android.app.Activity;
import android.os.Bundle;
import java.io.FileDescriptor;
import java.io.PrintWriter;

/** Stands in for the class Wear OS provides on a real watch, so tests can switch ambient mode on and off. */
public class WearableActivityController {
    public abstract static class AmbientCallback {
        public void onEnterAmbient(Bundle details) {}
        public void onUpdateAmbient() {}
        public void onExitAmbient() {}
        public void onInvalidateAmbientOffload() {}
    }

    public static AmbientCallback current;

    public WearableActivityController(String tag, Activity activity, AmbientCallback callback) { current = callback; }

    public void onCreate() {}
    public void onResume() {}
    public void onPause() {}
    public void onStop() {}
    public void onDestroy() {}
    public void setAmbientEnabled() {}
    public void setAmbientOffloadEnabled(boolean enabled) {}
    public void setAutoResumeEnabled(boolean enabled) {}
    public boolean isAmbient() { return false; }
    public void dump(String prefix, FileDescriptor fd, PrintWriter writer, String[] args) {}
}
