package com.ronan.qmusicwatch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ronan.qmusicwatch.model.UserProfile
import com.ronan.qmusicwatch.model.isVipActive
import com.ronan.qmusicwatch.model.normalizeEpochSeconds
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun WatchAccountSummary(
    name: String,
    profile: UserProfile?,
    profileLoaded: Boolean,
    profileError: String?,
    modifier: Modifier = Modifier,
    accountLabel: String? = null,
    signedOutHint: String? = null,
    avatar: @Composable () -> Unit,
) {
    val dimensions = LocalWatchDimensions.current
    val active = profile?.isVipActive() == true
    val expiry = normalizeEpochSeconds(profile?.vipExpireAt)
        ?.takeIf { profile?.isVip != false }
    val expiryText = remember(expiry) {
        expiry?.let {
            "到期 ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(it * 1_000L))}"
        }
    }
    val status = signedOutHint ?: when {
        active -> profile?.vipName.orEmpty().ifBlank { "会员有效" }
        expiry != null -> "会员已到期"
        !profileLoaded -> "正在读取会员状态"
        profileError != null && profile == null -> profileError
        profile?.isVip == false -> "未检测到会员权益"
        else -> "暂无法确认会员权益"
    }
    Column(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            avatar()
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = dimensions.bodySp.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                accountLabel?.let {
                    Text(it, color = WatchTextSecondary, fontSize = dimensions.secondarySp.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(status, color = if (active) WatchVip else WatchTextSecondary,
                    fontSize = dimensions.secondarySp.sp)
            }
        }
        if (signedOutHint == null && expiryText != null) {
            // Give the actual date and time the entire watch chord, not the
            // remaining width beside the avatar. System large text can wrap.
            Text(expiryText, Modifier.fillMaxWidth(), color = WatchTextSecondary,
                fontSize = dimensions.secondarySp.sp, textAlign = TextAlign.Center)
        }
    }
}
