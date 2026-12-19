package com.agentik8.maxcloud

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.agentik8.maxcloud.databinding.ActivityLoginBinding
import com.agentik8.maxcloud.max.CodeResult
import com.agentik8.maxcloud.max.Http
import com.agentik8.maxcloud.max.MaxApiException
import com.agentik8.maxcloud.max.MaxClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

class LoginActivity : AppCompatActivity() {
    companion object {
        private const val REQUEST_CAPTCHA = 701
        private const val STATE_CAPTCHA_PHONE = "pending_captcha_phone"
    }
    private lateinit var binding: ActivityLoginBinding

    private var client: MaxClient? = null
    private var authToken: String? = null
    private var passwordTrackId: String? = null
    private var pendingCaptchaPhone: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Запрещаем скриншоты и превью в списке приложений: на экране телефон, код и токен.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.sendCodeButton.setOnClickListener { sendCode() }
        binding.confirmButton.setOnClickListener { confirm() }
        binding.tokenButton.setOnClickListener { loginWithToken() }
        binding.copyDiagnosticsButton.setOnClickListener { Diagnostics.copy(this) }
        pendingCaptchaPhone = savedInstanceState?.getString(STATE_CAPTCHA_PHONE)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_CAPTCHA_PHONE, pendingCaptchaPhone)
        super.onSaveInstanceState(outState)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTCHA) return
        val phone = pendingCaptchaPhone
        pendingCaptchaPhone = null
        val captchaToken = data?.getStringExtra(CaptchaActivity.EXTRA_TOKEN).orEmpty()
        if (resultCode != RESULT_OK || captchaToken.isBlank() || phone.isNullOrBlank()) {
            binding.statusText.text = "Проверка CAPTCHA отменена. Нажмите «Отправить код», чтобы начать заново."
            return
        }
        launchBusy {
            binding.statusText.text = "Проверка пройдена. Запрашиваем SMS…"
            val c = ensureClient()
            authToken = c.startAuth(phone, captchaToken)
            showCodeEntry()
        }
    }

    override fun onDestroy() {
        client?.close()
        client = null
        super.onDestroy()
    }

    private fun newClient(): MaxClient = MaxClient(Http.get(applicationContext), Prefs.deviceId)

    private suspend fun ensureClient(): MaxClient {
        var current = client
        if (current == null || !current.isConnected) {
            current?.close()
            current = newClient()
            current.connect()
            current.hello()
            client = current
        }
        return current
    }

    private fun showCodeEntry() {
        passwordTrackId = null
        binding.codeInput.visibility = View.VISIBLE
        binding.confirmButton.visibility = View.VISIBLE
        binding.passwordInput.visibility = View.GONE
        binding.statusText.text = "Код отправлен. Введите его ниже."
    }

    private fun launchBusy(block: suspend () -> Unit) {
        lifecycleScope.launch {
            setBusy(true)
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.record(e, if (e is MaxApiException) "API Max: ${e.code}" else "Авторизация")
                binding.statusText.text = errorForUser(e)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun errorForUser(error: Exception): String {
        if (error is MaxApiException && error.code.startsWith("captcha.validation-")) {
            return "Max отклонил проверку CAPTCHA при запросе авторизации " +
                "(код ${error.code}, операция 17). Повторная отправка запроса не устранит эту ошибку. " +
                "Проверьте соединение и повторите проверку внутри приложения. " +
                "Не передавайте токен другим людям."
        }
        return error.message ?: error.toString()
    }

    private fun setBusy(busy: Boolean) {
        binding.progress.visibility = if (busy) View.VISIBLE else View.INVISIBLE
        binding.sendCodeButton.isEnabled = !busy
        binding.confirmButton.isEnabled = !busy
        binding.tokenButton.isEnabled = !busy
    }

    private fun normalizePhone(raw: String): String {
        var digits = raw.filter { it.isDigit() }
        // Принимаем номер в любом виде: 9991234567, 89991234567, 79991234567, +7 999 123-45-67.
        if (digits.length == 10) {
            digits = "7$digits"
        } else if (digits.length == 11 && (digits.startsWith("8") || digits.startsWith("7"))) {
            digits = "7" + digits.substring(1)
        }
        return "+$digits"
    }

    private fun sendCode() = launchBusy {
        val phone = normalizePhone(binding.phoneInput.text.toString())
        if (phone.length < 11) {
            binding.statusText.text = "Введите номер телефона полностью"
            return@launchBusy
        }
        binding.statusText.text = "Подключаемся к Max…"
        val c = ensureClient()
        try {
            authToken = c.startAuth(phone)
            showCodeEntry()
        } catch (e: MaxApiException) {
            if (!e.code.startsWith("captcha.validation-")) throw e
            val captchaLink = c.requestAuthCaptcha(phone)
            pendingCaptchaPhone = phone
            binding.statusText.text = "Откройте проверку безопасности внутри приложения…"
            startActivityForResult(
                Intent(this, CaptchaActivity::class.java)
                    .putExtra(CaptchaActivity.EXTRA_URL, captchaLink),
                REQUEST_CAPTCHA,
            )
        }
    }

    private fun confirm() = launchBusy {
        val c = client
        if (c == null || !c.isConnected) {
            binding.statusText.text = "Соединение потеряно — запросите код заново"
            return@launchBusy
        }
        val trackId = passwordTrackId
        if (trackId != null) {
            val password = binding.passwordInput.text.toString()
            if (password.isEmpty()) {
                binding.statusText.text = "Введите пароль"
                return@launchBusy
            }
            finishLogin(c.checkPassword(trackId, password))
            return@launchBusy
        }

        val code = binding.codeInput.text.toString().trim()
        val token = authToken
        if (code.isEmpty() || token == null) {
            binding.statusText.text = "Введите код из SMS"
            return@launchBusy
        }
        when (val result = c.checkCode(token, code)) {
            is CodeResult.Token -> {
                binding.codeInput.setText("")
                binding.codeInput.visibility = View.GONE
                finishLogin(result.value)
            }
            is CodeResult.Password -> {
                passwordTrackId = result.trackId
                // Код принят — поле больше не нужно, прячем и стираем его.
                binding.codeInput.setText("")
                binding.codeInput.visibility = View.GONE
                // На шаге пароля номер и «Получить код» не нужны.
                binding.phoneRow.visibility = View.GONE
                binding.sendCodeButton.visibility = View.GONE
                binding.passwordInput.visibility = View.VISIBLE
                binding.statusText.text = "Нужен пароль двухфакторной защиты" +
                    (result.hint?.takeIf { it.isNotEmpty() }?.let { " (подсказка: $it)" } ?: "")
            }
        }
    }

    private fun loginWithToken() = launchBusy {
        val token = extractToken(binding.tokenInput.text.toString())
        if (token.isEmpty()) {
            binding.statusText.text = "Вставьте токен"
            return@launchBusy
        }
        binding.statusText.text = "Проверяем токен…"
        val c = newClient()
        try {
            c.connect()
            c.hello()
            c.login(token)
        } finally {
            c.close()
        }
        finishLogin(token)
    }

    /** Принимает либо сам токен, либо JSON из localStorage (`__oneme_auth`) с полем token. */
    private fun extractToken(raw: String): String {
        val text = raw.trim().trim('"')
        if (text.startsWith("{")) {
            return try {
                JSONObject(text).optString("token", "")
            } catch (e: Exception) {
                ""
            }
        }
        return text
    }

    private suspend fun finishLogin(token: String) {
        // Сообщаем менеджеру паролей об успешном входе (чтобы он предложил сохранить пароль),
        // пока введённое значение ещё в поле.
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            getSystemService(android.view.autofill.AutofillManager::class.java)?.commit()
        }
        binding.tokenInput.setText("")
        binding.codeInput.setText("")
        binding.passwordInput.setText("")
        Prefs.token = token
        UploadManager.resetClient()
        client?.close()
        client = null
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
