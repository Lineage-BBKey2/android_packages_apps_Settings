/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.settings.applications.specialaccess.deviceadmin;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.app.ecm.EnhancedConfirmationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;

import com.android.internal.util.HexDump;
import com.android.settings.R;
import com.android.settingslib.RestrictedLockUtilsInternal;

/**
 * Navigation help after the system denies a supported BlackBerry Launcher admin request.
 * This activity has no ability to grant admin access or clear an ECM restriction.
 */
public class BlackBerryDeviceAdminGuidanceActivity extends Activity {
    private static final String TAG = "BlackBerryAdminGuidance";
    private static final String PACKAGE = "com.blackberry.blackberrylauncher";
    private static final ComponentName ADMIN = new ComponentName(PACKAGE,
            "com.blackberry.shortcuts.receiver.AdminReceiver");
    private static final byte[] CERTIFICATE = HexDump.hexStringToByteArray(
            "2C57985A7B46765617A029CC6AFAE861B"
            + "0E5EAAC3F9CAA0B29F41C49EBAF378B");
    private static final byte[] KRAB_CERTIFICATE = HexDump.hexStringToByteArray(
            "93940C5A5366D4D98F56730F109B9624"
                    + "967D8CD9BF4F055185161753B1915AEC");
    private static final int REQUEST_WARNING = 1;
    private static final String KEY_WARNING_RETURNED = "warning_returned";

    private boolean mWarningReturned;
    private AlertDialog mGuidance;

    static boolean startIfSupported(Activity activity, ComponentName admin, String action) {
        if (!DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN.equals(action)
                || !ADMIN.equals(admin) || !isSupported(activity)) {
            return false;
        }
        try {
            activity.startActivity(new Intent(activity, BlackBerryDeviceAdminGuidanceActivity.class));
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to start BlackBerry device admin guidance", e);
            return false;
        }
    }

    private static boolean isSupported(Context context) {
        try {
            final PackageManager pm = context.getPackageManager();
            final PackageInfo info = pm.getPackageInfo(PACKAGE, 0);
            final ActivityInfo receiver = pm.getReceiverInfo(ADMIN, 0);
            final UserManager users = context.getSystemService(UserManager.class);
            final DevicePolicyManager dpm = context.getSystemService(DevicePolicyManager.class);
            return info.applicationInfo != null
                    && UserHandle.getUserId(info.applicationInfo.uid) == UserHandle.myUserId()
                    && info.applicationInfo.enabled
                    && (info.getLongVersionCode() == 129 || info.getLongVersionCode() == 131)
                    && info.applicationInfo.targetSdkVersion == Build.VERSION_CODES.P
                    && receiver.enabled
                    && Manifest.permission.BIND_DEVICE_ADMIN.equals(receiver.permission)
                    && (pm.hasSigningCertificate(PACKAGE, CERTIFICATE,
                            PackageManager.CERT_INPUT_SHA256)
                            || (info.getLongVersionCode() == 131
                                    && pm.hasSigningCertificate(PACKAGE, KRAB_CERTIFICATE,
                                            PackageManager.CERT_INPUT_SHA256)))
                    && users != null && !users.hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL)
                    && dpm != null && !dpm.isAdminActive(ADMIN);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setHideOverlayWindows(true);
        setFinishOnTouchOutside(false);
        setResult(RESULT_CANCELED);

        if (!isSupported(this)) {
            finish();
            return;
        }
        if (savedInstanceState != null) {
            // Keep waiting for the original warning's result after recreation.
            mWarningReturned = savedInstanceState.getBoolean(KEY_WARNING_RETURNED);
            return;
        }

        try {
            // Use the normal warning flow and leave acknowledgement to PermissionController.
            final Intent warning = RestrictedLockUtilsInternal.checkIfRequiresEnhancedConfirmation(
                    this, Manifest.permission.BIND_DEVICE_ADMIN, PACKAGE);
            if (warning == null) {
                finish();
                return;
            }
            startActivityForResult(warning, REQUEST_WARNING);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to display restricted settings warning", e);
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_WARNING) {
            // The warning may return RESULT_CANCELED even after acknowledgement. The
            // authoritative eligibility check is the same one used by App info.
            mWarningReturned = true;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putBoolean(KEY_WARNING_RETURNED, mWarningReturned);
        super.onSaveInstanceState(outState);
    }

    private boolean canOpenAppInfo() {
        if (!isSupported(this)) {
            return false;
        }
        try {
            final EnhancedConfirmationManager manager =
                    getSystemService(EnhancedConfirmationManager.class);
            return manager != null
                    && RestrictedLockUtilsInternal.checkIfRequiresEnhancedConfirmation(
                            this, Manifest.permission.BIND_DEVICE_ADMIN, PACKAGE) != null
                    && manager.isClearRestrictionAllowed(PACKAGE);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "Unable to check BlackBerry device admin guidance eligibility", e);
            return false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (isFinishing() || !mWarningReturned) {
            return;
        }
        if (!canOpenAppInfo()) {
            finish();
            return;
        }
        if (mGuidance != null && mGuidance.isShowing()) {
            return;
        }
        mGuidance = new AlertDialog.Builder(this)
                .setTitle(R.string.blackberry_device_admin_guidance_title)
                .setMessage(R.string.blackberry_device_admin_guidance_message)
                .setPositiveButton(R.string.blackberry_device_admin_guidance_app_info,
                        (dialog, which) -> openAppInfoAndFinish())
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish())
                .create();
        mGuidance.show();
        mGuidance.getWindow().setHideOverlayWindows(true);
        mGuidance.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        Log.d(TAG, "Showing BlackBerry Launcher device admin setup guidance");
    }

    private void openAppInfoAndFinish() {
        // Recheck before navigating. No restriction or permission is changed.
        if (canOpenAppInfo()) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", PACKAGE, null)).setPackage(getPackageName()));
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to open BlackBerry Launcher app info", e);
            }
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        if (mGuidance != null) {
            mGuidance.dismiss();
        }
        super.onDestroy();
    }
}
