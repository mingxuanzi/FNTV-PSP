package com.qiaokes.fntv.spatial.ui.login

import com.qiaokes.fntv.spatial.data.remote.ServiceAuthorization
import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import com.qiaokes.fntv.spatial.R
import com.qiaokes.fntv.spatial.data.repository.AuthRepositoryImpl
import com.qiaokes.fntv.spatial.platform.FnIdLoginActivity
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.demo.OfflineWelcome
import com.qiaokes.fntv.spatial.ui.login.components.LoginIntro
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@Composable
fun LoginRoute(onBrowseDemos: () -> Unit) {
    // Do not create a history-reading login view model without an authorized service.
    if (!ServiceAuthorization.configured) {
        LoginScreen(state = LoginUiState(), onBrowseDemos = onBrowseDemos, onEvent = {})
        return
    }
    val viewModel: LoginViewModel = viewModel(factory = LoginViewModel.Factory)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val extractedFnId = AuthRepositoryImpl.extractFnId(state.server)

    LoginScreen(
        state = state,
        onBrowseDemos = onBrowseDemos,
        isFnIdServer = extractedFnId != null,
        onEvent = { event ->
            if (event is LoginEvent.Submit && !ServiceAuthorization.configured) {
                // A disabled submit action must never open a login WebView.
            } else if (event is LoginEvent.Submit && extractedFnId != null) {
                val intent = FnIdLoginActivity.intent(
                    context = context,
                    fnId = extractedFnId,
                    username = state.username.trim(),
                    password = state.password,
                    accessCode = state.accessCode.trim(),
                )
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } else {
                viewModel.dispatch(event)
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LoginScreen(
    state: LoginUiState,
    onBrowseDemos: () -> Unit,
    isFnIdServer: Boolean = false,
    onEvent: (LoginEvent) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 1040.dp
        val cardWidth = if (compact) 440.dp else 490.dp
        val outerPad = if (compact) 32.dp else 56.dp

        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = outerPad, vertical = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 28.dp else 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (ServiceAuthorization.configured) {
                LoginIntro(compact, Modifier.weight(1f))
            } else {
                OfflineWelcome(Modifier.weight(1f), onBrowseDemos)
            }

            Box(
                Modifier
                    .widthIn(min = 400.dp, max = cardWidth)
                    .fillMaxHeight(),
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
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (ServiceAuthorization.configured) {
                            "支持局域网 IP、域名直连或 FN ID（FN Connect）远程访问"
                        } else {
                            ServiceAuthorization.UNAVAILABLE
                        },
                        color = AppColors.textSecondary,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(22.dp))

                    TextField(
                        value = state.server,
                        enabled = ServiceAuthorization.configured,
                        onValueChange = { onEvent(LoginEvent.ServerChanged(it)) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("服务器地址 / IP / FN ID") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        colors = loginFieldColors(),
                    )
                    Spacer(Modifier.height(12.dp))
                    TextField(
                        value = state.username,
                        enabled = ServiceAuthorization.configured,
                        onValueChange = { onEvent(LoginEvent.UsernameChanged(it)) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("用户名") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        colors = loginFieldColors(),
                    )
                    Spacer(Modifier.height(12.dp))
                    TextField(
                        value = state.password,
                        enabled = ServiceAuthorization.configured,
                        onValueChange = { onEvent(LoginEvent.PasswordChanged(it)) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("密码") },
                        singleLine = true,
                        visualTransformation = if (state.showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Next,
                        ),
                        trailingContent = {
                            IconButton(
                                onClick = { onEvent(LoginEvent.TogglePasswordVisible) },
                                enabled = ServiceAuthorization.configured,
                                size = IconButtonDefaults.Small,
                                colors = IconButtonDefaults.iconButtonColors(
                                    Color.Transparent,
                                    AppColors.textSecondary,
                                ),
                            ) {
                                Glyph(
                                    symbol = if (state.showPassword) Glyphs.Eye else Glyphs.EyeOff,
                                    contentDescription = "显示或隐藏密码",
                                    size = 20.dp,
                                )
                            }
                        },
                        colors = loginFieldColors(),
                    )
                    Spacer(Modifier.height(12.dp))
                    TextField(
                        value = state.accessCode,
                        enabled = ServiceAuthorization.configured,
                        onValueChange = { onEvent(LoginEvent.AccessCodeChanged(it)) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("访问码（可选）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        colors = loginFieldColors(),
                    )
                    Spacer(Modifier.height(14.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = state.useHttps,
                                enabled = ServiceAuthorization.configured,
                                onCheckedChange = { onEvent(LoginEvent.HttpsChanged(it)) },
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("HTTPS 安全连接", color = AppColors.textSecondary, fontSize = 14.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = state.trustAll,
                                enabled = ServiceAuthorization.configured,
                                onCheckedChange = { onEvent(LoginEvent.TrustChanged(it)) },
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("信任自签名证书", color = AppColors.textSecondary, fontSize = 14.sp)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    if (state.error.isNotBlank()) {
                        Text(
                            text = state.error,
                            color = AppColors.danger,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    Button(
                        onClick = { onEvent(LoginEvent.Submit) },
                        size = ButtonDefaults.Regular,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        enabled = ServiceAuthorization.configured && !state.loading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.brandBlue,
                            contentColor = Color.White,
                        ),
                    ) {
                        Text(
                            text = when {
                                !ServiceAuthorization.configured -> "登录需要服务授权"
                                state.loading -> "正在连接服务器…"
                                isFnIdServer -> "使用 FN Connect 登录"
                                else -> "登录"
                            },
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (ServiceAuthorization.configured) Button(
                        onClick = onBrowseDemos,
                        enabled = !state.loading,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.Transparent,
                            contentColor = AppColors.brandBlue,
                        ),
                    ) {
                        Text("离线浏览原创样片", fontSize = 15.sp)
                    }
                    if (isFnIdServer) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "点击后将打开 FN Connect 授权页，也可以在授权页填写账号和密码。",
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (state.history.isEmpty()) "暂无登录记录" else "最近登录",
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
                                                    AuthRepositoryImpl.isFnId(item.domain) -> "FN Connect"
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
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = stringResource(R.string.client_credit),
                        color = AppColors.textTertiary,
                        fontSize = 11.sp,
                    )
                }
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
