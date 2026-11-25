package com.github.gotify.personal

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.MenuItem
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import com.github.gotify.R
import com.github.gotify.databinding.SettingsActivityBinding
import com.github.gotify.settings.ThemeHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zgotify.app.ApiInboxRemote
import com.zgotify.app.BackgroundNotifications
import com.zgotify.app.InboxSync
import com.zgotify.app.ProfileStore
import com.zgotify.app.RoomMessageCache
import org.json.JSONObject

internal class PersonalSettingsActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun diagnostics() {
        val detail = BackgroundNotifications.diagnostics(this)
        MaterialAlertDialogBuilder(this).setTitle(R.string.personal_diagnostics).setMessage(detail)
            .setPositiveButton(R.string.personal_close, null)
            .setNeutralButton(R.string.personal_copy_diagnostics) { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                    android.content.ClipData.newPlainText(getString(R.string.personal_diagnostics), detail))
            }.show()
    }

    private fun pending() {
        val profile = ProfileStore(this).active() ?: return
        withInbox({ it.pendingRows(profile.cacheKey) }) { changes ->
            val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.personal_pending)
                .setPositiveButton(R.string.personal_close, null)
            if (changes.isEmpty()) dialog.setMessage(R.string.personal_pending_empty)
            else dialog.setItems(changes.map { it.message.title }.toTypedArray()) { _, index ->
                val row = changes[index]
                fun resolve(keepLocal: Boolean) {
                    withInbox({ sync ->
                        if (keepLocal) sync.openMessage(profile.cacheKey, ApiInboxRemote(profile), row.message.id)
                        sync.resolve(profile.cacheKey, row.message.id, keepLocal)
                    }) { pending() }
                }
                MaterialAlertDialogBuilder(this).setTitle(row.message.title)
                    .setMessage(row.pending?.problem ?: "选择保留本机修改或采用服务器状态")
                    .setPositiveButton("保留本机") { _, _ -> resolve(true) }
                    .setNegativeButton("采用服务器") { _, _ -> resolve(false) }
                    .setNeutralButton(R.string.personal_cancel, null).show()
            }
            dialog.show()
        }
    }

    private fun <T> withInbox(operation: (InboxSync) -> T, done: (T) -> Unit) {
        worker.execute {
            val result = runCatching {
                val cache = RoomMessageCache(applicationContext)
                try { operation(InboxSync(cache)) } finally { cache.close() }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(done) { error ->
                    MaterialAlertDialogBuilder(this)
                        .setMessage(getString(R.string.personal_request_failed, error.message ?: error.javaClass.simpleName))
                        .setPositiveButton(R.string.personal_close, null).show()
                }
            }
        }
    }

    private fun changePassword(profile: com.zgotify.app.Profile) {
        val form = com.github.gotify.databinding.PersonalPasswordBinding.inflate(layoutInflater)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.personal_change_password_title, profile.username))
            .setView(form.root)
            .setNegativeButton(R.string.personal_cancel, null)
            .setPositiveButton(R.string.personal_change_password, null)
            .show()
        val submit = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        val cancel = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
        submit.setOnClickListener {
            val old = form.oldPassword.text.toString()
            val next = form.newPassword.text.toString()
            when {
                old.isEmpty() -> form.oldPassword.error = getString(R.string.personal_old_password_required)
                next.toByteArray(Charsets.UTF_8).size !in 12..72 ->
                    form.newPassword.error = getString(R.string.personal_password_length)
                next != form.confirmPassword.text.toString() ->
                    form.confirmPassword.error = getString(R.string.personal_password_mismatch)
                else -> {
                    submit.isEnabled = false
                    cancel.isEnabled = false
                    dialog.setCancelable(false)
                    val body = JSONObject().put("old_password", old).put("new_password", next)
                    worker.execute {
                        val result = runCatching {
                            com.zgotify.app.Api.request(profile, "POST", "/v1/password", body)
                            com.zgotify.app.ProfileStore(this).invalidateSession(profile)
                            com.zgotify.app.BackgroundNotifications.disconnected(profile)
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                            result.fold({
                                dialog.dismiss()
                                setResult(RESULT_OK)
                                finish()
                            }, { error ->
                                submit.isEnabled = true
                                cancel.isEnabled = true
                                dialog.setCancelable(true)
                                if (error is com.zgotify.app.ApiException && error.status == 401) {
                                    form.oldPassword.error = getString(R.string.personal_password_auth_failed)
                                } else {
                                    com.google.android.material.snackbar.Snackbar.make(form.root, getString(R.string.personal_request_failed,
                                        error.message ?: error.javaClass.simpleName), com.google.android.material.snackbar.Snackbar.LENGTH_LONG).show()
                                }
                            })
                        }
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = SettingsActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.appBarDrawer.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.personal_settings)
        if (savedInstanceState == null) supportFragmentManager.beginTransaction()
            .replace(R.id.settings, PersonalPreferences()).commit()
        PreferenceManager.getDefaultSharedPreferences(this).registerOnSharedPreferenceChangeListener(this)
    }

    override fun onDestroy() {
        worker.shutdown()
        PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    override fun onSharedPreferenceChanged(preferences: SharedPreferences?, key: String?) {
        if (key == getString(R.string.setting_key_theme)) {
            ThemeHelper.setTheme(this, preferences?.getString(key, getString(R.string.theme_default))
                ?: getString(R.string.theme_default))
        }
    }

    class PersonalPreferences : PreferenceFragmentCompat() {
        private val permission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) com.zgotify.app.BackgroundNotifications.setEnabled(requireContext(), true)
            updateReception()
        }
        private fun updateReception() {
            findPreference<androidx.preference.SwitchPreferenceCompat>("personal_background")?.isChecked =
                com.zgotify.app.BackgroundNotifications.enabled(requireContext())
        }
        override fun onResume() {
            super.onResume()
            updateReception()
            val profile = com.zgotify.app.ProfileStore(requireContext()).active()
            findPreference<Preference>("personal_account_summary")?.apply {
                isVisible = profile != null
                title = profile?.username
                summary = profile?.server
            }
            findPreference<Preference>("personal_change_password")?.isEnabled = !profile?.token.isNullOrEmpty()
        }
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.personal_preferences, rootKey)
            findPreference<Preference>("personal_diagnostics")?.setOnPreferenceClickListener {
                (requireActivity() as PersonalSettingsActivity).diagnostics()
                true
            }
            findPreference<Preference>("personal_pending")?.setOnPreferenceClickListener {
                (requireActivity() as PersonalSettingsActivity).pending()
                true
            }
            findPreference<Preference>("personal_change_password")?.setOnPreferenceClickListener {
                com.zgotify.app.ProfileStore(requireContext()).active()?.let {
                    (requireActivity() as PersonalSettingsActivity).changePassword(it)
                }
                true
            }
            findPreference<androidx.preference.SwitchPreferenceCompat>("personal_background")?.setOnPreferenceChangeListener { _, value ->
                if (value == true && android.os.Build.VERSION.SDK_INT >= 33) {
                    permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    false
                } else {
                    com.zgotify.app.BackgroundNotifications.setEnabled(requireContext(), value == true)
                    true
                }
            }
            findPreference<Preference>("personal_notifications")?.setOnPreferenceClickListener {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName))
                true
            }
            findPreference<Preference>("personal_battery")?.setOnPreferenceClickListener {
                val context = requireContext()
                val power = context.getSystemService(PowerManager::class.java)
                val intent = if (power.isIgnoringBatteryOptimizations(context.packageName)) {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                } else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}"))
                startActivity(intent)
                true
            }
            findPreference<Preference>("personal_app_settings")?.setOnPreferenceClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${requireContext().packageName}")))
                true
            }
        }
    }
}
