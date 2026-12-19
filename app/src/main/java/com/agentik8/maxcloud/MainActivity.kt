package com.agentik8.maxcloud

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.agentik8.maxcloud.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: UploadAdapter

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) enqueue(uris, persist = true)
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Prefs.token == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = UploadAdapter(
            onClick = { item -> UploadManager.retry(item.id) },
            onCancel = { item -> UploadManager.cancel(item.id) },
        )
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter

        binding.swipe.setOnRefreshListener { checkSession(force = true) }
        binding.pickButton.setOnClickListener { picker.launch(arrayOf("*/*")) }
        binding.cloudButton.setOnClickListener {
            startActivity(Intent(this, CloudFilesActivity::class.java))
        }
        binding.copyDiagnosticsButton.setOnClickListener { Diagnostics.copy(this) }
        binding.clearButton.setOnClickListener { UploadManager.clearFinished() }
        binding.logoutButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Выйти из аккаунта?")
                .setMessage("Токен будет удалён с устройства, очередь загрузок очистится.")
                .setPositiveButton("Выйти") { _, _ ->
                    UploadManager.logout()
                    startActivity(Intent(this, LoginActivity::class.java))
                    finish()
                }
                .setNegativeButton("Отмена", null)
                .show()
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    UploadManager.items.collect { list ->
                        adapter.submitList(list)
                        binding.emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    UploadManager.authRequired.collect { required ->
                        if (required) {
                            UploadManager.consumeAuthRequired()
                            startActivity(Intent(this@MainActivity, LoginActivity::class.java))
                            finish()
                        }
                    }
                }
            }
        }

        handleShare(intent)
    }

    override fun onStart() {
        super.onStart()
        // Автопроверка сессии при каждом входе в приложение.
        if (::binding.isInitialized) checkSession(force = false)
    }

    private var checking = false

    private fun checkSession(force: Boolean) {
        if (checking) {
            binding.swipe.isRefreshing = false
            return
        }
        checking = true
        binding.sessionText.text = "Сессия: проверка…"
        if (force) binding.swipe.isRefreshing = true
        lifecycleScope.launch {
            try {
                binding.sessionText.text = when (UploadManager.checkSession(force)) {
                    SessionState.OK -> "✓ Сессия активна"
                    SessionState.OFFLINE -> "⚠ Нет связи с Max — проверить не удалось"
                    SessionState.AUTH_LOST -> "Сессия недействительна — нужен повторный вход"
                }
            } finally {
                binding.swipe.isRefreshing = false
                checking = false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (Prefs.token != null) handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        val uris = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { uris.addAll(it) }
            }
            else -> return
        }
        intent.action = Intent.ACTION_MAIN
        if (uris.isNotEmpty()) enqueue(uris, persist = false)
    }

    private fun enqueue(uris: List<Uri>, persist: Boolean) {
        UploadManager.enqueue(uris, persist)
        ContextCompat.startForegroundService(this, Intent(this, UploadService::class.java))
    }
}
