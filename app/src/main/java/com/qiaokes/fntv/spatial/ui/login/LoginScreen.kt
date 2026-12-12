package com.qiaokes.fntv.spatial.ui.login

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TextFieldDefaults
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.qiaokes.fntv.spatial.data.remote.ServerAddress
import com.qiaokes.fntv.spatial.platform.FnIdLoginActivity
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.demo.OfflineWelcome
import com.qiaokes.fntv.spatial.ui.login.components.LoginLicense
import com.qiaokes.fntv.spatial.ui.theme.AppColors


@Composable
fun LoginRoute(onBrowseDemos: () -> Unit) {
    val model: LoginViewModel = viewModel(factory = LoginViewModel.Factory)
    val state by model.state.collectAsStateWithLifecycle()
    val context = LocalActivity.current ?: LocalContext.current
    val focus = LocalFocusManager.current

    fun leaveForm() {
        focus.clearFocus()
        model.dispatch(LoginEvent.HideCredentials)
    }

    LoginScreen(
        state = state,
        onBrowseDemos = {
            if (!state.loading) {
                leaveForm()
                onBrowseDemos()
            }
        },
        onOpenWeb = { url ->
            leaveForm()
            val intent = FnIdLoginActivity.intent(context, url)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, "无法打开网页版，请检查应用安装。", Toast.LENGTH_SHORT).show()
            }
        },
        onEvent = model::dispatch,
    )
}

@Composable
fun LoginScreen(
    state: LoginUiState,
    onBrowseDemos: () -> Unit,
    onOpenWeb: (String) -> Unit,
    onEvent: (LoginEvent) -> Unit,
) {
    var showLicense by remember { mutableStateOf(false) }
    val address = remember(state.server, state.useHttps) { ServerAddress.parse(state.server, state.useHttps) }
    val native = address?.nativeBase != null
    val plainHttp = (address?.nativeBase ?: address?.webUrl)?.startsWith("http://") == true
    val focus = LocalFocusManager.current

    fun submit() {
        if (state.loading) return
        focus.clearFocus()
        if (address != null && !native) onOpenWeb(address.webUrl) else onEvent(LoginEvent.Submit)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 1040.dp
        val cardWidth = if (compact) 440.dp else 490.dp
        val outerPad = if (compact) 32.dp else 56.dp
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = outerPad, vertical = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 28.dp else 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showLicense) {
                LoginLicense(Modifier.weight(1f), onBack = { showLicense = false })
            } else {
                OfflineWelcome(Modifier.weight(1f), onBrowseDemos)
            }
            Box(
                Modifier.widthIn(min = 400.dp, max = cardWidth).fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color.Vibrant.withVibrant(Vibrant.Light))
                        .border(1.dp, AppColors.border, RoundedCornerShape(28.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(32.dp),
                ) {
                    Text(
                        text = "登录飞牛影视",
                        color = AppColors.textPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 26.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "用 IP 或域名直连，或通过 FN ID 在飞牛网页登录。",
                        color = AppColors.textSecondary,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                    )
                    Spacer(Modifier.height(18.dp))
                    TextField(
                        value = state.server,
                        enabled = !state.loading,
                        onValueChange = { onEvent(LoginEvent.ServerChanged(it)) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("IP 地址、域名或 FN ID") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = if (native) ImeAction.Next else ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        colors = loginFieldColors(),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = when {
                            address == null -> "直连前，请在飞牛影视开启兼容服务。局域网 HTTP 默认端口为 8005。"
                            address.fnId != null -> "FN ID 将打开飞牛影视网页。只需在网页上登录，片库和播放也在网页中使用。"
                            !native -> "这是飞牛影视网页地址。请在打开的网页中登录并观看影片。"
                            else -> "请使用飞牛影视的兼容服务账号。局域网 HTTP 默认端口为 8005。"
                        },
                        color = AppColors.textSecondary,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                    )
                    if (native) {
                        Spacer(Modifier.height(12.dp))
                        NativeCredentials(state, onEvent, onSubmit = { submit() })
                    }
                    if (plainHttp) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "HTTP 连接未加密，请仅在可信局域网内使用。",
                            color = AppColors.danger,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                    if (state.error.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Text(state.error, color = AppColors.danger, fontSize = 14.sp, lineHeight = 20.sp)
                    }
                    Spacer(Modifier.height(18.dp))
                    Button(
                        onClick = { submit() },
                        size = ButtonDefaults.Regular,
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        enabled = !state.loading && state.server.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.brandBlue,
                            contentColor = Color.White,
                        ),
                    ) {
                        Text(
                            text = when {
                                state.loading -> "正在连接服务器…"
                                address?.fnId != null -> "使用 FN ID 网页登录"
                                address != null && !native -> "打开飞牛影视网页版"
                                else -> "登录"
                            },
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (native && address != null) {
                        Button(
                            onClick = { onOpenWeb(address.webUrl) },
                            enabled = !state.loading,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.Transparent,
                                contentColor = AppColors.brandBlue,
                            ),
                        ) {
                            Text("使用网页版", fontSize = 15.sp)
                        }
                    }
                    if (state.history.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        LoginHistory(state, onEvent)
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = if (showLicense) "返回原创样片" else "免费开源  ·  查看 GPLv3 许可",
                        modifier = Modifier.spatialHoverEffect().clickable { showLicense = !showLicense },
                        color = AppColors.brandBlue,
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun NativeCredentials(state: LoginUiState, onEvent: (LoginEvent) -> Unit, onSubmit: () -> Unit) {
    TextField(
        value = state.username,
        enabled = !state.loading,
        onValueChange = { onEvent(LoginEvent.UsernameChanged(it)) },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("账号") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        colors = loginFieldColors(),
    )
    Spacer(Modifier.height(12.dp))
    TextField(
        value = state.password,
        enabled = !state.loading,
        onValueChange = { onEvent(LoginEvent.PasswordChanged(it)) },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("密码") },
        singleLine = true,
        visualTransformation = if (state.showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onSubmit() }),
        trailingContent = {
            IconButton(
                onClick = { onEvent(LoginEvent.TogglePasswordVisible) },
                enabled = !state.loading,
                size = IconButtonDefaults.Small,
                colors = IconButtonDefaults.iconButtonColors(Color.Transparent, AppColors.textSecondary),
            ) {
                Glyph(
                    symbol = if (state.showPassword) Glyphs.Eye else Glyphs.EyeOff,
                    contentDescription = if (state.showPassword) "隐藏密码" else "显示密码",
                    size = 20.dp,
                )
            }
        },
        colors = loginFieldColors(),
    )
    if ("://" !in state.server) {
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = state.useHttps,
                enabled = !state.loading,
                onCheckedChange = { onEvent(LoginEvent.HttpsChanged(it)) },
            )
            Spacer(Modifier.width(8.dp))
            Text("HTTPS 安全连接", color = AppColors.textSecondary, fontSize = 14.sp)
        }
    }
}

@Composable
private fun LoginHistory(state: LoginUiState, onEvent: (LoginEvent) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "最近登录",
            color = AppColors.textSecondary,
            fontSize = 13.sp,
        )
        if (state.history.isNotEmpty()) {
            Button(
                onClick = { onEvent(LoginEvent.ToggleHistory) },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.Transparent,
                    contentColor = AppColors.brandBlue,
                ),
            ) {
                Text(
                    text = if (state.showHistory) "收起" else "选择历史记录",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
    if (state.showHistory && state.history.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(AppColors.surfaceControl),
        ) {
            state.history.forEachIndexed { index, item ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .spatialHoverEffect()
                        .clickable { onEvent(LoginEvent.SelectHistory(index)) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = item.account,
                            color = AppColors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                        )
                        Text(
                            text = "${item.domain}  ·  ${
                                when {
                                    ServerAddress.parse(item.domain, item.useHttps)?.fnId != null -> "FN ID 网页登录"
                                    item.useHttps -> "HTTPS"
                                    else -> "HTTP"
                                }
                            }",
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                        )
                    }
                    IconButton(
                        onClick = { onEvent(LoginEvent.DeleteHistory(index)) },
                        size = IconButtonDefaults.Small,
                        colors = IconButtonDefaults.iconButtonColors(
                            Color.Transparent,
                            AppColors.textTertiary,
                        ),
                    ) {
                        Glyph(Glyphs.Close, "删除记录", size = 16.dp)
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .spatialHoverEffect()
                    .clickable { onEvent(LoginEvent.ClearHistory) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("清空全部历史", color = AppColors.danger, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun loginFieldColors() = TextFieldDefaults.textFieldColors(
    backgroundColor = Color.White.copy(alpha = 0.36f),
    focusedColor = Color.White.copy(alpha = 0.56f),
    textColor = AppColors.textPrimary,
    placeholderColor = AppColors.textTertiary,
    errorColor = AppColors.danger,
)
