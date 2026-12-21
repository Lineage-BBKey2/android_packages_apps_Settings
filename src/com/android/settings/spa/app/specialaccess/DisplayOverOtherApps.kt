/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settings.spa.app.specialaccess

import android.Manifest
import android.app.AppOpsManager
import android.app.ecm.EnhancedConfirmationManager
import android.app.settings.SettingsEnums
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.android.internal.util.HexDump
import com.android.settings.R
import com.android.settings.overlay.FeatureFactory.Companion.featureFactory
import com.android.settingslib.RestrictedLockUtilsInternal
import com.android.settingslib.spa.widget.preference.Preference
import com.android.settingslib.spa.widget.preference.PreferenceModel
import com.android.settingslib.spaprivileged.model.app.AppOps
import com.android.settingslib.spaprivileged.template.app.AppOpPermissionListModel
import com.android.settingslib.spaprivileged.template.app.AppOpPermissionRecord
import com.android.settingslib.spaprivileged.template.app.TogglePermissionAppListProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object DisplayOverOtherAppsAppListProvider : TogglePermissionAppListProvider {
    override val permissionType = "DisplayOverOtherApps"
    override fun createModel(context: Context) = DisplayOverOtherAppsListModel(context)
}

class DisplayOverOtherAppsListModel(context: Context) : AppOpPermissionListModel(context) {
    override val pageTitleResId = R.string.system_alert_window_settings
    override val switchTitleResId = R.string.permit_draw_overlay
    override val footerResId = R.string.allow_overlay_description
    override val appOps = AppOps(AppOpsManager.OP_SYSTEM_ALERT_WINDOW)
    override val permission = Manifest.permission.SYSTEM_ALERT_WINDOW

    override fun setAllowed(record: AppOpPermissionRecord, newAllowed: Boolean) {
        super.setAllowed(record, newAllowed)
        logPermissionChange(newAllowed)
    }

    // TODO (b/349195999)
    override fun isChangeable(record: AppOpPermissionRecord): Boolean {
        if (record.app.packageName in
            context.resources.getStringArray(R.array.display_over_apps_permission_change_exempt)
            && record.app.isSystemApp()) {
            return false
        }
        return super.isChangeable(record)
    }

    // Keep the SPA restricted switch unchanged. Only add explanatory navigation below it
    // for the supported original Shade/Redactor APK when ECM actually blocks access.
    @Composable
    override fun InfoPageAdditionalContent(record: AppOpPermissionRecord, isAllowed: () -> Boolean?) {
        if (record.app.packageName != BLACKBERRY_SHADE ||
            UserHandle.getUserId(record.app.uid) != UserHandle.myUserId()
        ) return

        val allowed = isAllowed()
        if (allowed != false) return

        val pageContext = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        var guidance by remember(pageContext, record) {
            mutableStateOf<OverlayGuidance?>(null)
        }

        // The native warning may make the App info overflow action available. Recheck
        // on return from it, and again after the user visits App info.
        LaunchedEffect(pageContext, record, lifecycleOwner) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                guidance = withContext(Dispatchers.IO) {
                    getBlackBerryOverlayGuidance(pageContext, record)
                }
            }
        }

        val current = guidance ?: return
        val titleText = stringResource(
            if (current.openAppInfo) R.string.blackberry_overlay_spa_app_info
            else R.string.blackberry_overlay_spa_review_restriction
        )
        val summaryText = stringResource(
            if (current.openAppInfo) R.string.blackberry_overlay_spa_app_info_summary
            else R.string.blackberry_overlay_spa_review_restriction_summary
        )
        Preference(object : PreferenceModel {
            override val title = titleText
            override val summary = { summaryText }
            override val onClick = {
                // Do not use a cached eligibility decision or open another package's settings.
                val latest = if (isAllowed() == false) {
                    getBlackBerryOverlayGuidance(pageContext, record)
                } else null
                guidance = latest
                if (latest != null) {
                    try {
                        pageContext.startActivity(latest.intent)
                    } catch (e: ActivityNotFoundException) {
                        Log.w(TAG, "Unable to open BlackBerry overlay guidance", e)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Unable to open BlackBerry overlay guidance", e)
                    }
                }
                Unit
            }
        })
    }

    private data class OverlayGuidance(val intent: Intent, val openAppInfo: Boolean)

    private fun getBlackBerryOverlayGuidance(
        pageContext: Context,
        record: AppOpPermissionRecord,
    ): OverlayGuidance? {
        if (record.app.packageName != BLACKBERRY_SHADE ||
            UserHandle.getUserId(record.app.uid) != UserHandle.myUserId()
        ) return null

        return try {
            val pm = pageContext.packageManager
            val info = pm.getPackageInfo(BLACKBERRY_SHADE, PackageManager.GET_PERMISSIONS)
            val app = info.applicationInfo ?: return null
            if (app.uid != record.app.uid || !app.enabled ||
                info.longVersionCode != 53L ||
                app.targetSdkVersion != Build.VERSION_CODES.O ||
                info.requestedPermissions?.contains(Manifest.permission.SYSTEM_ALERT_WINDOW) != true ||
                !pm.hasSigningCertificate(
                    BLACKBERRY_SHADE, BLACKBERRY_CERTIFICATE, PackageManager.CERT_INPUT_SHA256
                ) || !isChangeable(record)
            ) return null

            val userManager = pageContext.getSystemService(UserManager::class.java) ?: return null
            if (userManager.hasUserRestriction(UserManager.DISALLOW_APPS_CONTROL) ||
                switchRestrictionKeys.any { userManager.hasUserRestriction(it) }
            ) return null

            val warning = RestrictedLockUtilsInternal.checkIfRequiresEnhancedConfirmation(
                pageContext, enhancedConfirmationKey ?: return null, BLACKBERRY_SHADE
            ) ?: return null

            val manager = pageContext.getSystemService(EnhancedConfirmationManager::class.java)
            // Match the existing App info menu's eligibility check. Never clear ECM here.
            val canOpenAppInfo = manager?.isClearRestrictionAllowed(BLACKBERRY_SHADE) == true
            val action = if (canOpenAppInfo) {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", BLACKBERRY_SHADE, null)
                ).setPackage(pageContext.packageName)
            } else warning

            Log.d(TAG, "Privacy Shade compatibility: overlay ECM guidance, appInfo=$canOpenAppInfo")
            OverlayGuidance(action, canOpenAppInfo)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to check BlackBerry overlay guidance", e)
            null
        }
    }

    private fun logPermissionChange(newAllowed: Boolean) {
        val category = when {
            newAllowed -> SettingsEnums.APP_SPECIAL_PERMISSION_APPDRAW_ALLOW
            else -> SettingsEnums.APP_SPECIAL_PERMISSION_APPDRAW_DENY
        }
        featureFactory.metricsFeatureProvider.action(context, category, "")
    }

    private companion object {
        const val TAG = "DisplayOverOtherApps"
        const val BLACKBERRY_SHADE = "com.blackberry.privacyfilter"
        val BLACKBERRY_CERTIFICATE = HexDump.hexStringToByteArray(
            "2C57985A7B46765617A029CC6AFAE861B" +
                "0E5EAAC3F9CAA0B29F41C49EBAF378B"
        )
    }
}
