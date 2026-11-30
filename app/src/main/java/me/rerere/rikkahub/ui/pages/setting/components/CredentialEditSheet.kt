package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.ApiCredential
import me.rerere.ai.provider.ApiProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.displayName
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import kotlin.uuid.Uuid

/**
 * 一条密钥的编辑弹窗；[credential] 为空时是新建。
 *
 * 协议是固定的四个选项加「跟随提供商」：用户不用自己填请求格式，
 * 选中哪个协议就由分发层交给对应的 provider 实现。
 */
@Composable
internal fun CredentialEditSheet(
    provider: ProviderSetting.ApiKey,
    credential: ApiCredential?,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onCommit: (ApiCredential) -> Unit,
) {
    var name by remember(credential) { mutableStateOf(credential?.name.orEmpty()) }
    var apiKey by remember(credential) { mutableStateOf(credential?.apiKey.orEmpty()) }
    // 每条密钥都要有明确的协议，新建时先选中提供商的默认值
    var protocol by remember(credential) {
        mutableStateOf(credential?.protocol ?: provider.baseProtocol)
    }
    var enabled by remember(credential) { mutableStateOf(credential?.enabled ?: true) }
    var useBearerAuth by remember(credential) { mutableStateOf(credential?.useBearerAuth ?: false) }
    var visible by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(
                    if (credential == null) R.string.setting_provider_page_api_key_add
                    else R.string.setting_provider_page_api_key_edit
                ),
                style = MaterialTheme.typography.titleMediumEmphasized,
            )

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.setting_provider_page_api_key_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it.trim() },
                label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (visible) VisualTransformation.None
                else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(
                            imageVector = if (visible) HugeIcons.ViewOff else HugeIcons.View,
                            contentDescription = null,
                        )
                    }
                },
            )

            Text(
                text = stringResource(R.string.setting_provider_page_api_key_protocol),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ApiProtocol.entries.forEach { option ->
                    FilterChip(
                        selected = protocol == option,
                        onClick = { protocol = option },
                        label = { Text(option.displayName(provider)) },
                    )
                }
            }

            if (protocol == ApiProtocol.ANTHROPIC_MESSAGES) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_api_key_bearer),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = useBearerAuth, onCheckedChange = { useBearerAuth = it })
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.setting_provider_page_api_key_enabled),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (credential != null) {
                    TextButton(onClick = onDelete) {
                        Text(
                            text = stringResource(R.string.delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = {
                        onCommit(
                            ApiCredential(
                                id = credential?.id ?: Uuid.random(),
                                name = name.trim(),
                                apiKey = apiKey.trim(),
                                protocol = protocol,
                                enabled = enabled,
                                useBearerAuth = useBearerAuth,
                            )
                        )
                    },
                    enabled = apiKey.isNotBlank(),
                ) {
                    Text(stringResource(R.string.confirm))
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
