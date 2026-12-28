package com.halna.voicediary.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Switch
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.halna.voicediary.recording.FootprintService
import com.halna.voicediary.recording.LocationCollector
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import com.halna.voicediary.data.HeartRateSample
import com.halna.voicediary.data.SleepSessionItem
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLocationAlt
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.halna.voicediary.data.FootprintRefresh
import com.halna.voicediary.data.LifeHealth
import com.halna.voicediary.data.LifeLocation
import com.halna.voicediary.data.LifeOverview
import com.halna.voicediary.data.LifeWeather
import com.halna.voicediary.data.PlaceStay
import com.halna.voicediary.data.PlaceTotal
import com.halna.voicediary.data.SavedPlace

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LifeStatusTabContent(
    overview: LifeOverview,
    hasLocationPermission: Boolean,
    hasBackgroundLocation: Boolean,
    hasActivityPermission: Boolean,
    healthConnectAvailable: Boolean,
    hasHealthConnectPermission: Boolean,
    onRequestLocation: () -> Unit,
    onRequestBackgroundLocation: () -> Unit,
    onRequestActivity: () -> Unit,
    onRequestHealthConnect: () -> Unit,
    onOpenHealthConnectSettings: () -> Unit,
    footprintRefresh: FootprintRefresh,
    onRefreshFootprints: () -> Unit,
    healthRefresh: FootprintRefresh = FootprintRefresh(),
    onRefreshHealth: () -> Unit = {},
    onSavePlace: (category: String, name: String) -> Unit,
    onDeletePlace: (placeId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    var placeDialogCategory by remember { mutableStateOf<String?>(null) }
    var placeDialogName by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1) Location + Live Weather Hero Card
        item(key = "location_weather_hero") {
            LocationWeatherCard(
                location = overview.currentLocation,
                weather = overview.weather,
                hasLocationPermission = hasLocationPermission,
                onRequestLocation = onRequestLocation,
                refreshing = footprintRefresh.busy,
                onRefresh = onRefreshFootprints
            )
        }

        // 2) Quick Place Tagging (家 / 上班 / 吃饭 / 自定义)
        item(key = "place_tagging") {
            PlaceTaggingCard(
                hasLocation = overview.currentLocation?.lat != null,
                savedPlaces = overview.savedPlaces,
                onQuickSave = { cat, defaultName ->
                    if (cat == "home" || cat == "work") {
                        onSavePlace(cat, defaultName)
                    } else {
                        placeDialogCategory = cat
                        placeDialogName = overview.currentLocation?.poi?.ifBlank { "" } ?: ""
                    }
                },
                onDeletePlace = onDeletePlace
            )
        }

        // 3) Today's Stays & Dwell Time
        item(key = "today_stays") {
            StaysDwellCard(
                stays = overview.stays,
                placeTotals = overview.placeTotals,
                refresh = footprintRefresh,
                onRefresh = onRefreshFootprints
            )
        }

        // 4) Body & Health Overview (Exercise / Heart Rate / Sleep)
        item(key = "health_cards") {
            HealthOverviewSection(
                health = overview.health,
                healthHistory = overview.healthHistory,
                healthConnectAvailable = healthConnectAvailable,
                hasHealthConnectPermission = hasHealthConnectPermission,
                hasActivityPermission = hasActivityPermission,
                healthRefresh = healthRefresh,
                onRefreshHealth = onRefreshHealth,
                onRequestHealthConnect = onRequestHealthConnect,
                onRequestActivity = onRequestActivity,
                onOpenHealthConnectSettings = onOpenHealthConnectSettings
            )
        }

        // 5) Permissions & Background Sync Status
        item(key = "life_permissions") {
            PermissionsStatusCard(
                hasLocation = hasLocationPermission,
                hasBackgroundLocation = hasBackgroundLocation,
                hasActivity = hasActivityPermission,
                healthConnectAvailable = healthConnectAvailable,
                hasHealthConnect = hasHealthConnectPermission,
                onRequestLocation = onRequestLocation,
                onRequestBackgroundLocation = onRequestBackgroundLocation,
                onRequestActivity = onRequestActivity,
                onRequestHealthConnect = onRequestHealthConnect
            )
        }

        item(key = "life_bottom_pad") {
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (placeDialogCategory != null) {
        val cat = placeDialogCategory!!
        val title = if (cat == "dining") "标记吃饭地点" else "标记常去地点"
        val hint = if (cat == "dining") "如：楼下面馆 / 公司食堂 / 海底捞" else "如：健身房 / 图书馆 / 父母家"
        AlertDialog(
            onDismissRequest = { placeDialogCategory = null },
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "会把当前位置（250米范围）记为该地点，以后自动统计你在这里呆了多久。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = placeDialogName,
                        onValueChange = { placeDialogName = it },
                        label = { Text("地点名称") },
                        placeholder = { Text(hint) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val finalName = placeDialogName.trim().ifBlank {
                            if (cat == "dining") "常去餐厅" else "常去地点"
                        }
                        onSavePlace(cat, finalName)
                        placeDialogCategory = null
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { placeDialogCategory = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun LocationWeatherCard(
    location: LifeLocation?,
    weather: LifeWeather?,
    hasLocationPermission: Boolean,
    onRequestLocation: () -> Unit,
    refreshing: Boolean,
    onRefresh: () -> Unit
) {
    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LocationOn,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Column {
                        Text(
                            text = location?.placeName?.ifBlank { null }
                                ?: if (hasLocationPermission) "正在获取位置…" else "未开启定位权限",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subAddr = listOfNotNull(
                            location?.address?.takeIf { it.isNotBlank() && it != location.placeName },
                            location?.recordedAt?.takeIf { it.length >= 16 }?.substring(11, 16)?.let { "更新于 $it" }
                        ).joinToString(" · ")
                        if (subAddr.isNotBlank()) {
                            Text(
                                text = subAddr,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                IconButton(onClick = onRefresh, enabled = !refreshing) {
                    Icon(
                        imageVector = Icons.Rounded.MyLocation,
                        contentDescription = "采集足迹并刷新位置和天气",
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            if (!hasLocationPermission) {
                FilledTonalButton(onClick = onRequestLocation) {
                    Text("开启定位权限以查看实时天气与停留时长")
                }
            } else if (weather != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${weather.icon} ${weather.condition} ${weather.temperatureC?.let { "${it}°C" } ?: ""}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (weather.tempMinC != null && weather.tempMaxC != null) {
                                Text(
                                    text = "${weather.tempMinC}° ~ ${weather.tempMaxC}°",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        val details = listOfNotNull(
                            weather.apparentC?.let { "体感 ${it}°C" },
                            weather.humidityPct?.let { "湿度 ${it}%" },
                            weather.rainProbabilityPct?.let { "降雨 ${it}%" },
                            weather.windKmh?.let { "风速 ${it} km/h" }
                        ).joinToString(" · ")
                        if (details.isNotBlank()) {
                            Text(
                                text = details,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (weather.advice.isNotBlank()) {
                            Text(
                                text = weather.advice,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = "等待定位上传后自动获取当地实时天气与穿衣/带伞提醒。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaceTaggingCard(
    hasLocation: Boolean,
    savedPlaces: List<SavedPlace>,
    onQuickSave: (category: String, defaultName: String) -> Unit,
    onDeletePlace: (String) -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "标记当前位置（自动识别家 / 上班 / 吃饭）",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(
                    onClick = { onQuickSave("home", "家") },
                    enabled = hasLocation,
                    label = { Text("设为家") },
                    leadingIcon = { Icon(Icons.Rounded.Home, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = { onQuickSave("work", "公司") },
                    enabled = hasLocation,
                    label = { Text("设为上班") },
                    leadingIcon = { Icon(Icons.Rounded.Work, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = { onQuickSave("dining", "常去餐厅") },
                    enabled = hasLocation,
                    label = { Text("标记吃饭") },
                    leadingIcon = { Icon(Icons.Rounded.Restaurant, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                AssistChip(
                    onClick = { onQuickSave("custom", "常去地点") },
                    enabled = hasLocation,
                    label = { Text("自定义") },
                    leadingIcon = { Icon(Icons.Rounded.AddLocationAlt, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
            }

            if (savedPlaces.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    savedPlaces.forEach { place ->
                        val prefix = when (place.category) {
                            "home" -> "🏠 "
                            "work" -> "💼 "
                            "dining" -> "🍜 "
                            else -> "📍 "
                        }
                        InputChip(
                            selected = false,
                            onClick = {},
                            label = { Text("$prefix${place.name}") },
                            trailingIcon = {
                                IconButton(
                                    onClick = { onDeletePlace(place.id) },
                                    modifier = Modifier.size(18.dp)
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "删除", modifier = Modifier.size(14.dp))
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoFootprintControl() {
    val context = LocalContext.current
    val tracking by FootprintService.state.collectAsStateWithLifecycle()
    var denied by remember { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        denied = !LocationCollector.hasLocationPermission(context)
        if (!denied) FootprintService.setEnabled(context, true)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("自动采集足迹", style = MaterialTheme.typography.titleSmall)
            Text(
                if (tracking.enabled) tracking.detail else "移动 5 分钟一次，静止 30 分钟一次，静止满 1 小时后每小时一次。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = tracking.enabled, onCheckedChange = { enabled ->
            denied = false
            if (enabled && !LocationCollector.hasLocationPermission(context)) {
                permissions.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
            } else {
                FootprintService.setEnabled(context, enabled)
            }
        })
    }
    Text(
        when {
            denied -> "请在系统设置中允许声记使用位置。"
            !tracking.enabled && tracking.detail.isNotEmpty() -> tracking.detail
            else -> "开启后在后台定位并同步到已配对服务器。服务中断后会尝试恢复，可在此处或通知中停止。"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun StaysDwellCard(
    stays: List<PlaceStay>,
    placeTotals: List<PlaceTotal>,
    refresh: FootprintRefresh,
    onRefresh: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Rounded.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = "今日停留足迹",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                FilledTonalButton(onClick = onRefresh, enabled = !refresh.busy) {
                    if (refresh.busy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (refresh.busy) "采集中" else "采集足迹")
                }
            }
            if (!refresh.busy && refresh.message.isNotEmpty()) {
                Text(refresh.message, style = MaterialTheme.typography.bodySmall)
            }

            AutoFootprintControl()

            if (placeTotals.isEmpty() && stays.isEmpty()) {
                Text(
                    text = "暂时没有停留记录。也可以点「采集足迹」单独记录一次。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                if (placeTotals.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        placeTotals.take(5).forEach { tot ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${categoryEmoji(tot.category)} ${tot.placeName}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = formatMinutesZh(tot.totalMinutes),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                if (stays.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "时间线",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        stays.asReversed().take(8).forEach { st ->
                            val startHm = if (st.startedAt.length >= 16) st.startedAt.substring(11, 16) else ""
                            val endHm = if (st.endedAt.length >= 16) st.endedAt.substring(11, 16) else ""
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "$startHm - $endHm  ${st.placeName}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = formatMinutesZh(st.durationMinutes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthOverviewSection(
    health: LifeHealth?,
    healthHistory: List<LifeHealth>,
    healthConnectAvailable: Boolean,
    hasHealthConnectPermission: Boolean,
    hasActivityPermission: Boolean,
    healthRefresh: FootprintRefresh,
    onRefreshHealth: () -> Unit,
    onRequestHealthConnect: () -> Unit,
    onRequestActivity: () -> Unit,
    onOpenHealthConnectSettings: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "今日身体与健康",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            FilledTonalButton(onClick = onRefreshHealth, enabled = !healthRefresh.busy) {
                if (healthRefresh.busy) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                }
                Text(if (healthRefresh.busy) "同步中" else "刷新健康")
            }
        }
        if (!healthRefresh.busy && healthRefresh.message.isNotEmpty()) {
            Text(
                text = healthRefresh.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        // 1) Steps & Exercise Card
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.DirectionsRun, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text("运动与步数", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                val steps = health?.steps
                if (steps != null || (health?.workouts?.isNotEmpty() == true)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Text(
                            text = "${steps ?: 0} 步",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        val meta = listOfNotNull(
                            health?.distanceKm?.let { "${it} km" },
                            health?.activeCaloriesKcal?.let { "$it kcal" },
                            health?.activeMinutes?.let { "运动 ${it} 分" }
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    health?.workouts?.forEach { w ->
                        val cal = w.caloriesKcal?.let { " · $it kcal" } ?: ""
                        Text(
                            text = "• ${w.type}  ${formatMinutesZh(w.durationMinutes)}$cal",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        text = if (hasActivityPermission || hasHealthConnectPermission) {
                            "今日暂无步数/运动记录，走动几步后下拉刷新即可看到。"
                        } else {
                            "授权「运动识别」或「Health Connect」即可自动读取步数与锻炼记录。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 2) Heart Rate & Sleep side-by-side / stacked cards
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Heart rate card
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.Favorite, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                        Text("心率", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                    val hr = health?.heartRate
                    if (hr?.latestBpm != null || hr?.restingBpm != null) {
                        Text(
                            text = if (hr.latestBpm != null) "${hr.latestBpm} bpm" else "静息 ${hr.restingBpm} bpm",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        if (hr.latestBpm != null) {
                            Text(
                                text = if (hr.measuredAt.length >= 16) "测于 ${hr.measuredAt.substring(5, 16).replace('T', ' ')}" else "测量时间未知",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (hr.minBpm != null && hr.maxBpm != null) {
                            Text(
                                text = "范围 ${hr.minBpm}~${hr.maxBpm}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (hr.latestBpm != null && hr.restingBpm != null) {
                            Text(
                                text = "静息 ${hr.restingBpm} bpm",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Text(
                            text = "暂无心率\n需手表同步至 Health Connect",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Sleep card
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.Bedtime, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(18.dp))
                        Text("已同步睡眠", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                    val sl = health?.sleep
                    if (sl != null && sl.totalMinutes > 0) {
                        Text(
                            text = formatMinutesZh(sl.totalMinutes),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        if (sl.bedtime.length >= 16 && sl.wakeTime.length >= 16) {
                            Text(
                                text = "${sl.bedtime.substring(11, 16)} ~ ${sl.wakeTime.substring(11, 16)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val stages = listOfNotNull(
                            sl.deepMinutes?.let { "深${it}m" },
                            sl.lightMinutes?.let { "浅${it}m" },
                            sl.remMinutes?.let { "REM${it}m" }
                        ).joinToString(" ")
                        if (stages.isNotBlank()) {
                            Text(
                                text = stages,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Text(
                            text = "暂无睡眠\n需在健康 App 开启 Health Connect 同步",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (health != null || healthHistory.isNotEmpty()) {
            HealthHistoryTableCard(
                todayHealth = health,
                history = healthHistory.ifEmpty { listOfNotNull(health) }
            )
        }

        if (healthConnectAvailable && !hasHealthConnectPermission) {
            FilledTonalButton(
                onClick = onRequestHealthConnect,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("一键授权 Health Connect（读取心率 / 睡眠 / 运动）")
            }
        } else if (!healthConnectAvailable) {
            OutlinedButton(
                onClick = onOpenHealthConnectSettings,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("查看系统 Health Connect（手表/手环数据桥接）")
            }
        } else if (!hasActivityPermission) {
            OutlinedButton(
                onClick = onRequestActivity,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("开启手机硬件计步权限（无手表也能计步）")
            }
        }
    }
}

@Composable
private fun HealthHistoryTableCard(
    todayHealth: LifeHealth?,
    history: List<LifeHealth>
) {
    var tab by remember { mutableStateOf(0) } // 0 = 心率表, 1 = 睡眠表
    var showTodaySamples by remember { mutableStateOf(false) }

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "心率与睡眠历史表",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "近 ${history.size} 天",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                ) {
                    Text("心率表")
                }
                SegmentedButton(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                ) {
                    Text("睡眠表")
                }
            }

            if (tab == 0) {
                val todaySamples = todayHealth?.heartRate?.samples.orEmpty()
                if (todaySamples.size >= 2) {
                    HeartRateTrendChart(samples = todaySamples)
                }
                if (todaySamples.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "今日采样 ${todaySamples.size} 个时间点",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = { showTodaySamples = !showTodaySamples }) {
                            Text(if (showTodaySamples) "收起明细" else "查看今日明细")
                        }
                    }
                    if (showTodaySamples) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text("时间", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                Text("心率", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
                            }
                            HorizontalDivider()
                            todaySamples.asReversed().take(24).forEach { pt ->
                                val t = if (pt.time.length >= 16) pt.time.substring(11, 16) else pt.time
                                Row(modifier = Modifier.fillMaxWidth()) {
                                    Text(t, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                    Text("${pt.bpm} bpm", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // Multi-day heart-rate table
                val hrRows = history.filter { it.heartRate != null }
                if (hrRows.isEmpty()) {
                    Text(
                        text = "暂无历史心率记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text("日期", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1.1f))
                            Text("最新", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1.1f))
                            Text("范围", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1.1f))
                            Text("均/静", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1.0f))
                        }
                        HorizontalDivider()
                        hrRows.forEach { day ->
                            val hr = day.heartRate!!
                            val dateShort = if (day.date.length >= 10) day.date.substring(5, 10) else day.date
                            val latestStr = hr.latestBpm?.let { bpm ->
                                val hm = if (hr.measuredAt.length >= 16) " ${hr.measuredAt.substring(11, 16)}" else ""
                                "$bpm$hm"
                            } ?: "-"
                            val rangeStr = if (hr.minBpm != null && hr.maxBpm != null) "${hr.minBpm}~${hr.maxBpm}" else "-"
                            val avgRest = "${hr.avgBpm ?: "-"}/${hr.restingBpm ?: "-"}"
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(dateShort, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1.1f))
                                Text(latestStr, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.weight(1.1f))
                                Text(rangeStr, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.weight(1.1f))
                                Text(avgRest, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.weight(1.0f))
                            }
                        }
                    }
                }
            } else {
                // Sleep tab: today's segments (if multiple) + multi-day sleep table
                val todaySessions: List<SleepSessionItem> = todayHealth?.sleep?.sessions.orEmpty()
                if (todaySessions.size >= 2) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "今日睡眠分段（${todaySessions.size} 段）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        todaySessions.forEach { seg ->
                            val b = if (seg.bedtime.length >= 16) seg.bedtime.substring(11, 16) else ""
                            val w = if (seg.wakeTime.length >= 16) seg.wakeTime.substring(11, 16) else ""
                            val stages = listOfNotNull(
                                seg.deepMinutes?.let { "深$it" },
                                seg.lightMinutes?.let { "浅$it" },
                                seg.remMinutes?.let { "R$it" }
                            ).joinToString("/")
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "$b ~ $w",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = formatMinutesZh(seg.totalMinutes) + if (stages.isNotBlank()) " ($stages)" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                    }
                }

                val slRows = history.filter { (it.sleep?.totalMinutes ?: 0) > 0 }
                if (slRows.isEmpty()) {
                    Text(
                        text = "暂无历史睡眠记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val maxSleepMin = slRows.maxOf { it.sleep?.totalMinutes ?: 0 }.coerceAtLeast(480)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Text("日期", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.95f))
                            Text("时长", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1.05f))
                            Text("起止", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1.45f))
                            Text("深/浅/R", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, modifier = Modifier.weight(1.15f))
                        }
                        HorizontalDivider()
                        slRows.forEach { day ->
                            val sl = day.sleep!!
                            val dateShort = if (day.date.length >= 10) day.date.substring(5, 10) else day.date
                            val durShort = "${sl.totalMinutes / 60}h${(sl.totalMinutes % 60).toString().padStart(2, '0')}m"
                            val span = if (sl.bedtime.length >= 16 && sl.wakeTime.length >= 16) {
                                "${sl.bedtime.substring(11, 16)}~${sl.wakeTime.substring(11, 16)}"
                            } else "-"
                            val stages = if (sl.deepMinutes != null || sl.lightMinutes != null || sl.remMinutes != null) {
                                "${sl.deepMinutes ?: "-"}/${sl.lightMinutes ?: "-"}/${sl.remMinutes ?: "-"}"
                            } else "-"
                            val ratio = (sl.totalMinutes.toFloat() / maxSleepMin.toFloat()).coerceIn(0.08f, 1f)
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(dateShort, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, modifier = Modifier.weight(0.95f))
                                    Text(durShort, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.tertiary, textAlign = TextAlign.End, modifier = Modifier.weight(1.05f))
                                    Text(span, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.weight(1.45f))
                                    Text(stages, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.weight(1.15f))
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(2.dp))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(ratio)
                                            .height(4.dp)
                                            .background(MaterialTheme.colorScheme.tertiary, RoundedCornerShape(2.dp))
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeartRateTrendChart(samples: List<HeartRateSample>) {
    val lineColor = MaterialTheme.colorScheme.error
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val minBpm = samples.minOf { it.bpm }
    val maxBpm = samples.maxOf { it.bpm }
    val span = (maxBpm - minBpm).coerceAtLeast(10)
    val firstTime = samples.first().time.let { if (it.length >= 16) it.substring(11, 16) else it }
    val lastTime = samples.last().time.let { if (it.length >= 16) it.substring(11, 16) else it }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "今日心率走势",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "最低 $minBpm · 最高 $maxBpm bpm",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .padding(vertical = 4.dp)
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            // Subtle horizontal guide lines
            for (frac in listOf(0f, 0.5f, 1f)) {
                val y = h * frac
                drawLine(color = gridColor.copy(alpha = 0.45f), start = Offset(0f, y), end = Offset(w, y), strokeWidth = 1f)
            }

            val path = Path()
            val denom = (samples.size - 1).coerceAtLeast(1).toFloat()
            samples.forEachIndexed { idx, pt ->
                val x = (idx / denom) * w
                val normY = ((pt.bpm - minBpm).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                val y = h - normY * (h - 8f) - 4f
                if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                color = lineColor,
                style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            // Highlight latest sample dot
            val lastNormY = ((samples.last().bpm - minBpm).toFloat() / span.toFloat()).coerceIn(0f, 1f)
            val lastY = h - lastNormY * (h - 8f) - 4f
            drawCircle(color = lineColor, radius = 6f, center = Offset(w, lastY))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(firstTime, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(lastTime, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PermissionsStatusCard(
    hasLocation: Boolean,
    hasBackgroundLocation: Boolean,
    hasActivity: Boolean,
    healthConnectAvailable: Boolean,
    hasHealthConnect: Boolean,
    onRequestLocation: () -> Unit,
    onRequestBackgroundLocation: () -> Unit,
    onRequestActivity: () -> Unit,
    onRequestHealthConnect: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "数据权限状态（全部经 AES-256 加密同步，仅你和哈尔娜可见）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(
                    onClick = onRequestLocation,
                    label = { Text(if (hasLocation) "✓ 定位已开" else "开启定位") }
                )
                AssistChip(
                    onClick = onRequestBackgroundLocation,
                    label = { Text(if (hasBackgroundLocation) "✓ 后台定位已开" else "开启始终定位") }
                )
                AssistChip(
                    onClick = onRequestActivity,
                    label = { Text(if (hasActivity) "✓ 计步已开" else "开启计步") }
                )
                if (healthConnectAvailable) {
                    AssistChip(
                        onClick = onRequestHealthConnect,
                        label = { Text(if (hasHealthConnect) "✓ Health Connect" else "授权 Health Connect") }
                    )
                }
            }
        }
    }
}

private fun categoryEmoji(cat: String): String = when (cat) {
    "home" -> "🏠"
    "work" -> "💼"
    "dining" -> "🍜"
    "custom" -> "📍"
    else -> "📌"
}

private fun formatMinutesZh(minutes: Int): String {
    val m = minutes.coerceAtLeast(0)
    return if (m >= 60) "${m / 60}小时${m % 60}分" else "${m}分钟"
}
