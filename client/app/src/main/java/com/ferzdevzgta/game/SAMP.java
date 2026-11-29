package com.ferzdevzgta.game;

import android.os.Bundle;
import android.util.Log;

//import com.google.firebase.crashlytics.FirebaseCrashlytics;
import com.joom.paranoid.Obfuscate;
import com.ferzdevzgta.game.ui.AttachEdit;
import com.ferzdevzgta.game.ui.LoadingScreen;
import com.ferzdevzgta.game.ui.dialog.DialogManager;

@Obfuscate
public class SAMP extends GTASA implements HeightProvider.HeightListener {

    private static final String TAG = "SAMP";
    private static SAMP instance;

    private DialogManager mDialog;
    private HeightProvider mHeightProvider;

    private AttachEdit mAttachEdit;
    private LoadingScreen mLoadingScreen;

    public static SAMP getInstance() {
        return instance;
    }


    private void showLoadingScreen() {
        runOnUiThread(() -> {
            if (mLoadingScreen != null) {
                mLoadingScreen.setStatus(R.string.loading_status_engine);
                mLoadingScreen.show();
            }
        });
    }

    private void hideLoadingScreen() {
        runOnUiThread(() -> {
            if (mLoadingScreen != null) {
                mLoadingScreen.hide();
            }
        });
    }

    public void setPauseState(boolean pause) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mDialog == null || mAttachEdit == null) {
                    return;
                }
                if (pause) {
                    mDialog.hideWithoutReset();
                    mAttachEdit.hideWithoutReset();
                } else {
                    if (mDialog.isShow)
                        mDialog.showWithOldContent();
                    if (mAttachEdit.isShow)
                        mAttachEdit.showWithoutReset();
                }
            }
        });
    }

    public void exitGame() {
        //FirebaseCrashlytics.getInstance().setCrashlyticsCollectionEnabled(false);
        finishAndRemoveTask();
        System.exit(0);
    }

    public void showDialog(int dialogId, int dialogTypeId, byte[] bArr, byte[] bArr2, byte[] bArr3, byte[] bArr4) {
        // The engine hands these over as windows-1251 bytes, the same encoding the response is
        // written in. Decoding with the platform default turns every non-ASCII name into mojibake.
        final String caption = new String(bArr, DialogManager.CHARSET);
        final String content = new String(bArr2, DialogManager.CHARSET);
        final String leftBtnText = new String(bArr3, DialogManager.CHARSET);
        final String rightBtnText = new String(bArr4, DialogManager.CHARSET);
        runOnUiThread(() -> { this.mDialog.show(dialogId, dialogTypeId, caption, content, leftBtnText, rightBtnText); });
    }
    private void showEditObject() {
        runOnUiThread(() -> {
            if (mAttachEdit != null) {
                mAttachEdit.show();
            }
        });
    }

    private void hideEditObject() {
        runOnUiThread(() -> {
            if (mAttachEdit != null) {
                mAttachEdit.hide();
            }
        });
    }


    @Override
    public void onCreate(Bundle savedInstanceState) {
        Log.i(TAG, "**** onCreate");
        super.onCreate(savedInstanceState);

        mDialog     = new DialogManager(this);
        mAttachEdit = new AttachEdit(this);
        mLoadingScreen = new LoadingScreen(this);
        instance = this;

        // The loading screen names the phase it is in. The engine owns the frame loop, so the
        // phase is announced here and advanced by the callbacks below rather than guessed.
        mLoadingScreen.setStatus(R.string.loading_status_data);

        try {
            initializeSAMP();
        } catch (UnsatisfiedLinkError e5) {
            Log.e(TAG, e5.getMessage());
        }
    }

    private native void initializeSAMP();

    @Override
    public void onStart() {
        Log.i(TAG, "**** onStart");
        super.onStart();
    }

    @Override
    public void onRestart() {
        Log.i(TAG, "**** onRestart");
        super.onRestart();
    }

    @Override
    public void onResume() {
        Log.i(TAG, "**** onResume");
        super.onResume();
    }

    @Override
    public void onPause() {
        Log.i(TAG, "**** onPause");
        super.onPause();
    }

    @Override
    public void onStop() {
        Log.i(TAG, "**** onStop");
        super.onStop();
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "**** onDestroy");
        // The static instance outlived the Activity and held its window, its views and its GL
        // context. Dropping it here is what makes a second launch start with a clean object.
        if (instance == this) {
            instance = null;
        }
        if (mDialog != null) {
            mDialog.release();
            mDialog = null;
        }
        if (mLoadingScreen != null) {
            // Its handler posts a delayed "slow" tick; left running it fires into a dead window.
            mLoadingScreen.destroy();
            mLoadingScreen = null;
        }
        mAttachEdit = null;
        mHeightProvider = null;
        super.onDestroy();
    }

    @Override
    public void onHeightChanged(int orientation, int height) { }
}
