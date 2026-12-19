package com.agentik8.maxcloud

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
    private var checkingSession = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) enqueue(uris, persist = true)
    }
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Prefs.token == null) {
            openLogin()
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
        binding.pickButton.setOnClickListener { picker.launch(arrayOf("*/*")) }
        binding.cloudButton.setOnClickListener { startActivity(Intent(this, CloudFilesActivity::class.java)) }
        binding.checkSessionButton.setOnClickListener { checkSession(true) }
        binding.copyDiagnosticsButton.setOnClickListener { Diagnostics.copy(this) }
        binding.logoutButton.setOnClickListener {
            UploadManager.logout()
            openLogin()
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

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
                            openLogin()
                        }
                    }
                }
            }
        }
        checkSession(false)
    }

    private fun checkSession(showToast: Boolean) {
        if (checkingSession) return
        checkingSession = true
        binding.checkSessionButton.isEnabled = false
        binding.sessionStatus.text = "Проверка сессии Max…"
        lifecycleScope.launch {
            try {
                if (SessionMonitor.check(this@MainActivity)) {
                    binding.sessionStatus.text = "Сессия активна · сервер отвечает"
                    if (showToast) Toast.makeText(this@MainActivity, "Сессия Max активна", Toast.LENGTH_SHORT).show()
                } else {
                    binding.sessionStatus.text = "Сессия завершена — войдите снова"
                    openLogin()
                }
            } catch (e: Exception) {
                binding.sessionStatus.text = "Статус не определён: нет ответа от Max"
                if (showToast) Toast.makeText(this@MainActivity, "Проверка не удалась: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                checkingSession = false
                if (!isFinishing) binding.checkSessionButton.isEnabled = true
            }
        }
    }

    private fun openLogin() {
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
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
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uris.addAll(it) }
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
