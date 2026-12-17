package com.timelock.im.demo.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.timelock.im.demo.DemoSessionStore
import com.timelock.im.demo.R
import com.timelock.im.sdk.TLIMCallback
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.TLIMError
import com.timelock.im.sdk.TLIMOptions
import org.json.JSONObject

/**
 * Demo 登录页：
 * 1) UserId + Token 直连真实自研 IM 服务端（与 iOS 真机实时互通）
 * 2) 手机号 + 密码调用 `/server/user-manage/login` 获取凭据自动登录
 * 3) 一键「离线 UI 体验模式」零依赖预览全套最新 iOS 风格 IM UI
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var etBaseUrl: EditText
    private lateinit var etCustomWs: EditText
    private lateinit var etUserId: EditText
    private lateinit var etToken: EditText
    private lateinit var etPhone: EditText
    private lateinit var etPassword: EditText
    private lateinit var layoutTokenForm: View
    private lateinit var layoutPasswordForm: View
    private lateinit var btnLogin: Button
    private lateinit var btnDemoMock: Button
    private var awaitingAuth = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_login)
        bindViews()
        val savedUid = DemoSessionStore.getUserId(this)
        val savedToken = DemoSessionStore.getToken(this)
        when {
            TLIMClient.getInstance().isLoggedIn -> goMain()
            DemoSessionStore.isOfflineMockMode(this) -> enterOfflineDemoMode()
            savedUid.isNotEmpty() && savedToken.isNotEmpty() ->
                loginSdkAndGoMain(savedUid, savedToken, DemoSessionStore.getNickname(this))
        }
    }

    override fun onDestroy() {
        if (awaitingAuth) {
            awaitingAuth = false
            TLIMClient.getInstance().logout()
        }
        super.onDestroy()
    }

    private fun bindViews() {
        val rgEnv = findViewById<RadioGroup>(R.id.rg_env)
        val rbDev = findViewById<RadioButton>(R.id.rb_env_dev)
        val rbProd = findViewById<RadioButton>(R.id.rb_env_prod)
        etBaseUrl = findViewById(R.id.et_base_url)
        etCustomWs = findViewById(R.id.et_custom_ws)

        val rgMode = findViewById<RadioGroup>(R.id.rg_login_mode)
        layoutTokenForm = findViewById(R.id.layout_token_form)
        layoutPasswordForm = findViewById(R.id.layout_password_form)
        etUserId = findViewById(R.id.et_user_id)
        etToken = findViewById(R.id.et_token)
        etPhone = findViewById(R.id.et_phone)
        etPassword = findViewById(R.id.et_password)
        btnLogin = findViewById(R.id.btn_login)
        btnDemoMock = findViewById(R.id.btn_demo_mock)

        val savedBase = DemoSessionStore.getBaseUrl(this)
        etBaseUrl.setText(savedBase)
        etCustomWs.setText(DemoSessionStore.getCustomWsUrl(this))
        if (savedBase == TLIMOptions.DEFAULT_PROD_BASE_URL) {
            rbProd.isChecked = true
        } else {
            rbDev.isChecked = true
        }

        rgEnv.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == R.id.rb_env_dev) {
                etBaseUrl.setText(TLIMOptions.DEFAULT_DEV_BASE_URL)
            } else if (checkedId == R.id.rb_env_prod) {
                etBaseUrl.setText(TLIMOptions.DEFAULT_PROD_BASE_URL)
            }
        }

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            val tokenMode = checkedId == R.id.rb_mode_token
            layoutTokenForm.visibility = if (tokenMode) View.VISIBLE else View.GONE
            layoutPasswordForm.visibility = if (tokenMode) View.GONE else View.VISIBLE
        }

        btnLogin.setOnClickListener {
            val isTokenMode = rgMode.checkedRadioButtonId == R.id.rb_mode_token
            if (isTokenMode) {
                performTokenLogin()
            } else {
                performPasswordLogin()
            }
        }

        btnDemoMock.setOnClickListener {
            enterOfflineDemoMode()
        }
    }

    private fun setBusy(busy: Boolean) {
        btnLogin.isEnabled = !busy
        btnLogin.setText(if (busy) R.string.login_verifying else R.string.login_connect)
        btnDemoMock.isEnabled = !busy
        etBaseUrl.isEnabled = !busy
        etCustomWs.isEnabled = !busy
    }

    private fun applyServerOptions() {
        val baseUrl = etBaseUrl.text.toString().trim().ifEmpty { TLIMOptions.DEFAULT_DEV_BASE_URL }
        val customWs = etCustomWs.text.toString().trim()
        TLIMClient.getInstance().updateOptions(DemoSessionStore.buildOptions(this, baseUrl, customWs))
    }

    private fun performTokenLogin() {
        val uid = etUserId.text.toString().trim()
        val token = etToken.text.toString().trim()
        if (uid.isEmpty() || token.isEmpty()) {
            Toast.makeText(this, "请输入 userId 和 token", Toast.LENGTH_SHORT).show()
            return
        }
        applyServerOptions()
        loginSdkAndGoMain(uid, token, uid)
    }

    private fun performPasswordLogin() {
        val phone = etPhone.text.toString().trim()
        val password = etPassword.text.toString().trim()
        if (phone.isEmpty() || password.isEmpty()) {
            Toast.makeText(this, "请输入手机号与密码", Toast.LENGTH_SHORT).show()
            return
        }
        applyServerOptions()
        setBusy(true)

        TLIMClient.getInstance().restClient().postJson(
            pathOrUrl = "/server/user-manage/login",
            params = mapOf(
                "phone" to phone,
                "password" to password,
                "loginType" to 2,
                "phoneCode" to "86"
            )
        ) { success, _, data, msg ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val obj = data as? JSONObject
                val uid = obj?.optString("userId").orEmpty()
                val token = obj?.optString("token").orEmpty()
                val nickname = obj?.optString("userName").orEmpty().ifEmpty { phone }
                if (!success || uid.isEmpty() || token.isEmpty()) {
                    setBusy(false)
                    Toast.makeText(this, msg ?: "登录失败，请检查账号密码或服务地址", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                loginSdkAndGoMain(uid, token, nickname)
            }
        }
    }

    private fun enterOfflineDemoMode() {
        applyServerOptions()
        loginSdkAndGoMain(DemoSessionStore.OFFLINE_USER_ID, "", "演示用户", offline = true)
    }

    private fun loginSdkAndGoMain(
        userId: String,
        token: String,
        nickname: String,
        offline: Boolean = false
    ) {
        if (!offline && userId == DemoSessionStore.OFFLINE_USER_ID) {
            setBusy(false)
            Toast.makeText(this, "该账号仅用于离线演示", Toast.LENGTH_SHORT).show()
            return
        }
        val client = TLIMClient.getInstance()
        val options = client.getOptions()
        setBusy(true)
        awaitingAuth = true
        val callback = object : TLIMCallback {
            override fun onSuccess() {
                if (!awaitingAuth) return
                awaitingAuth = false
                if (isFinishing || isDestroyed) {
                    client.logout()
                    return
                }
                DemoSessionStore.saveSession(
                    this@LoginActivity, options.baseUrl, options.customWsUrl.orEmpty(),
                    userId, token, nickname, offlineMock = offline
                )
                if (offline) DemoSessionStore.seedDemoConversationsIfEmpty()
                goMain()
            }

            override fun onError(code: Int, error: String) {
                if (!awaitingAuth) return
                awaitingAuth = false
                // 冷启动时网络可能尚未恢复。超时不应丢失下次重试所需的凭据。
                if (code != TLIMError.REQUEST_TIMEOUT && code != TLIMError.NETWORK_DISCONNECTED) {
                    DemoSessionStore.clearSession(this@LoginActivity)
                }
                setBusy(false)
                Toast.makeText(this@LoginActivity, error, Toast.LENGTH_SHORT).show()
            }
        }
        if (offline) {
            client.login(userId, token, nickname, connectSocket = false, callback = callback)
        } else {
            client.loginAndWaitForAuth(userId, token, nickname, callback)
        }
    }

    private fun goMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
