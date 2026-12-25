package top.aaa000111.maid.location

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import top.aaa000111.maid.R

/** 由用户点击后申请前台定位；拒绝后不循环弹窗，永久拒绝时进入应用设置。 */
@Composable
fun LocationPermissionCard() {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val preferences = remember(context) { context.getSharedPreferences("location_permissions", Context.MODE_PRIVATE) }
    var granted by remember { mutableStateOf(LocationContext.hasPermission(context)) }
    var showRationale by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = LocationContext.hasPermission(context)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = LocationContext.hasPermission(context)
    }
    fun request() {
        preferences.edit().putBoolean("requested", true).apply()
        launcher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
    }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.location_permission_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.location_permission_description), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(if (granted) R.string.location_permission_granted else R.string.location_permission_missing))
            OutlinedButton(onClick = {
                val rationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true ||
                    activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) == true
                when {
                    granted || (preferences.getBoolean("requested", false) && !rationale) -> {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                    }
                    rationale -> showRationale = true
                    else -> request()
                }
            }) {
                Text(stringResource(if (granted) R.string.location_permission_manage else R.string.location_permission_request))
            }
        }
    }
    if (showRationale) {
        AlertDialog(
            onDismissRequest = { showRationale = false },
            title = { Text(stringResource(R.string.location_permission_title)) },
            text = { Text(stringResource(R.string.location_permission_description)) },
            confirmButton = {
                TextButton(onClick = { showRationale = false; request() }) {
                    Text(stringResource(R.string.location_permission_request))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRationale = false }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
        )
    }
}
