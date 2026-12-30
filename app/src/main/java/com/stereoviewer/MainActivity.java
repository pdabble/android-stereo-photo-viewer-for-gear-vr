package com.stereoviewer;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;

/** The app on the phone's own screen: choose the folder, look through photos, try the settings. */
public final class MainActivity extends ViewerActivity {
    /** Set when the headset view gave up, so that we do not send the user straight back to it. */
    static final String EXTRA_PROBLEM = "problem";
    private static final int PICK_FOLDER = 1;
    private static final int SAMSUNG_USB = 0x04E8;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String problem = getIntent().getStringExtra(EXTRA_PROBLEM);
        if (problem != null) {
            android.widget.Toast.makeText(this, problem, android.widget.Toast.LENGTH_LONG).show();
        } else if (Intent.ACTION_MAIN.equals(getIntent().getAction()) && prefs.contains("folder")
                && VrActivity.available(this) && headsetAttached()) {
            // Started from inside the headset by way of the phone icon.
            startActivity(new Intent(this, VrActivity.class));
            finish();
            return;
        }
        // The headset cannot show this question, so it is settled here, on the phone.
        if (!mayRead()) requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 0);
    }

    private boolean headsetAttached() {
        UsbManager usb = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (usb != null) for (UsbDevice d : usb.getDeviceList().values()) if (d.getVendorId() == SAMSUNG_USB) return true;
        return false;
    }

    @Override void createScreen() {
        view.output = StereoView.Output.values()[prefs.getInt("output", StereoView.Output.FLAT.ordinal())];
        setContentView(view);
        view.requestFocus();
    }

    @Override void refresh() { view.invalidate(); }

    @Override boolean surround() { return false; }

    @Override String[] folderPrompt() {
        return new String[]{"Stereo Viewer", "Tap to choose the folder with your 3D photos"};
    }

    @Override String screenLine() {
        return new String[]{"Screen: 3D, squeezed halves", "Screen: 3D, full halves", "Screen: 2D"}[view.output.ordinal()];
    }

    @Override void changeScreen(int by) {
        view.output = StereoView.Output.values()[Math.floorMod(view.output.ordinal() + by, 3)];
        prefs.edit().putInt("output", view.output.ordinal()).apply();
    }

    @Override String lastLine() { return "Use Android's folder picker"; }

    @Override void lastAction() { systemPicker(); }

    @Override String menuHint() { return "Tap a line. ‹ and › change a value."; }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) {
            view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (view.menu != null || view.browser != null) onBack();
        else super.onBackPressed();
    }

    @Override void pickFolder() {
        if (mayRead()) browse();
        else systemPicker();
    }

    @SuppressWarnings("deprecation")
    private void systemPicker() {
        refresh();
        try {
            // Some phones hide the internal storage in this picker unless asked to show it.
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .putExtra("android.provider.extra.SHOW_ADVANCED", true)
                    .putExtra("android.content.extra.SHOW_ADVANCED", true), PICK_FOLDER);
        } catch (ActivityNotFoundException e) {
            say("This phone has no folder picker", "Share photos to Stereo Viewer from another app instead");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_FOLDER || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        prefs.edit().putString("folder", tree.toString()).remove("last").apply();
        open(new Intent(Intent.ACTION_MAIN));
    }
}
