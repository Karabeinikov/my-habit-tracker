package com.example.habittracker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.work.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

val HABIT_COLORS: List<Int> = listOf(
    0xFF4CAF50.toInt(), 0xFF2196F3.toInt(), 0xFFFF9800.toInt(), 0xFFE91E63.toInt(),
    0xFF9C27B0.toInt(), 0xFF00BCD4.toInt(), 0xFFFF5722.toInt(), 0xFF795548.toInt()
)
fun habitColor(c: Int) = Color(c)

data class Habit(
    val id: String, val name: String, val goalPerYear: Int = 0,
    val reminderDay: Int = 0, val reminderHour: Int = 9,
    val colorValue: Int = 0xFF4CAF50.toInt(),
    val photoPath: String? = null,
    val comments: Map<String, String> = emptyMap()
) {
    fun completedDateIn(y: Int, m: Int): LocalDate? =
        comments.keys.map { LocalDate.parse(it) }.firstOrNull { it.year == y && it.monthValue == m }
    fun isDoneIn(y: Int, m: Int) = completedDateIn(y, m) != null
    fun commentFor(d: LocalDate) = comments[d.toString()] ?: ""
    fun monthsDoneInYear(y: Int) = (1..12).count { isDoneIn(y, it) }
}

enum class ThemeMode { LIGHT, DARK, SYSTEM }

class SettingsRepo(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun loadTheme(): ThemeMode {
        val s = p.getString("theme", "LIGHT") ?: "LIGHT"
        return try { ThemeMode.valueOf(s) } catch (e: Exception) { ThemeMode.LIGHT }
    }
    fun saveTheme(m: ThemeMode) { p.edit().putString("theme", m.name).apply() }
}

class HabitRepository(context: Context) {
    private val p = context.getSharedPreferences("habits", Context.MODE_PRIVATE)
    fun loadHabits(): List<Habit> {
        val arr = JSONArray(p.getString("data", "[]") ?: "[]")
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val co = o.optJSONObject("comments") ?: JSONObject()
            val cm = mutableMapOf<String, String>()
            co.keys().forEach { k -> cm[k] = co.getString(k) }
            Habit(
                id = o.getString("id"), name = o.getString("name"),
                goalPerYear = o.optInt("goal", 0), reminderDay = o.optInt("reminderDay", 0),
                reminderHour = o.optInt("reminderHour", 9),
                colorValue = o.optInt("color", 0xFF4CAF50.toInt()),
                photoPath = o.optString("photo", "").ifBlank { null },
                comments = cm
            )
        }
    }
    fun saveHabits(list: List<Habit>) {
        val arr = JSONArray()
        list.forEach { h ->
            val o = JSONObject()
            o.put("id", h.id); o.put("name", h.name); o.put("goal", h.goalPerYear)
            o.put("reminderDay", h.reminderDay); o.put("reminderHour", h.reminderHour)
            o.put("color", h.colorValue)
            if (h.photoPath != null) o.put("photo", h.photoPath)
            val co = JSONObject(); h.comments.forEach { (k, v) -> co.put(k, v) }
            o.put("comments", co); arr.put(o)
        }
        p.edit().putString("data", arr.toString()).apply()
    }
}

class HabitViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val repo = HabitRepository(app)
    private val settings = SettingsRepo(app)
    val habits = mutableStateOf<List<Habit>>(emptyList())
    val viewYear = mutableStateOf(LocalDate.now().year)
    val viewMonth = mutableStateOf(LocalDate.now().monthValue)
    val themeMode = mutableStateOf(settings.loadTheme())

    init { habits.value = repo.loadHabits(); rescheduleAll() }

    fun setTheme(m: ThemeMode) { themeMode.value = m; settings.saveTheme(m) }
    fun addHabit(name: String, goal: Int, remDay: Int, remHour: Int, colorValue: Int) {
        if (name.isBlank()) return
        habits.value = habits.value + Habit(
            UUID.randomUUID().toString(), name.trim(),
            goal.coerceIn(0, 12), remDay.coerceIn(0, 28), remHour.coerceIn(0, 23), colorValue
        )
        persist(); rescheduleAll()
    }
    fun updateHabit(h: Habit) {
        habits.value = habits.value.map { if (it.id == h.id) h else it }
        persist(); rescheduleAll()
    }
    fun deleteHabit(id: String) {
        habits.value.firstOrNull { it.id == id }?.photoPath?.let { File(it).delete() }
        habits.value = habits.value.filter { it.id != id }
        persist(); ReminderScheduler.cancel(getApplication(), id)
    }
    fun toggleDate(habitId: String, date: LocalDate, comment: String = "") {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            val d = date.toString(); val same = h.comments.containsKey(d)
            val other = h.comments.filterKeys { s ->
                val ld = LocalDate.parse(s)
                !(ld.year == date.year && ld.monthValue == date.monthValue)
            }.toMutableMap()
            h.copy(comments = if (same) other else other.apply { put(d, comment) })
        }
        persist()
    }
    fun removeDate(habitId: String, date: LocalDate) {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            h.copy(comments = h.comments - date.toString())
        }
        persist()
    }
    fun setPhoto(habitId: String, path: String?) {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            h.photoPath?.let { old -> if (old != path) File(old).delete() }
            h.copy(photoPath = path)
        }
        persist()
    }
    fun prevMonth() {
        var y = viewYear.value; var m = viewMonth.value - 1
        if (m < 1) { m = 12; y-- }
        viewYear.value = y; viewMonth.value = m
    }
    fun nextMonth() {
        var y = viewYear.value; var m = viewMonth.value + 1
        if (m > 12) { m = 1; y++ }
        viewYear.value = y; viewMonth.value = m
    }
    fun exportCsv(): String {
        val sb = StringBuilder("Задача;Год;Месяц;День;Комментарий\n")
        habits.value.forEach { h ->
            h.comments.entries.sortedBy { it.key }.forEach { (ds, c) ->
                val ld = LocalDate.parse(ds)
                sb.append("${esc(h.name)};${ld.year};${ld.monthValue};${ld.dayOfMonth};${esc(c)}\n")
            }
        }
        return sb.toString()
    }
    private fun esc(s: String) =
        if (s.contains(';') || s.contains('\n') || s.contains('"')) "\"${s.replace("\"", "\"\"")}\"" else s
    private fun rescheduleAll() = habits.value.forEach { ReminderScheduler.schedule(getApplication(), it) }
    private fun persist() = repo.saveHabits(habits.value)
}

object ReminderScheduler {
    fun schedule(app: android.app.Application, habit: Habit) {
        cancel(app, habit.id)
        if (habit.reminderDay <= 0) return
        val now = LocalDate.now()
        var next = LocalDate.of(now.year, now.monthValue, habit.reminderDay)
        if (!next.isAfter(now)) next = next.plusMonths(1)
        val delay = TimeUnit.DAYS.toMillis(ChronoUnit.DAYS.between(now, next)) +
                TimeUnit.HOURS.toMillis(habit.reminderHour.toLong())
        val data = workDataOf("habit_id" to habit.id, "habit_name" to habit.name)
        val req = PeriodicWorkRequestBuilder<ReminderWorker>(31, TimeUnit.DAYS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS).setInputData(data)
            .addTag("habit_${habit.id}").build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(
            "reminder_${habit.id}", ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req
        )
    }
    fun cancel(app: android.app.Application, habitId: String) {
        WorkManager.getInstance(app).cancelAllWorkByTag("habit_$habitId")
    }
}

class ReminderWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val name = inputData.getString("habit_name") ?: "Задача"
        val id = inputData.getString("habit_id") ?: "0"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Напоминания", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return Result.success()
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Напоминание").setContentText("Пора выполнить: $name")
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true).build()
        NotificationManagerCompat.from(applicationContext).notify(id.hashCode(), n)
        return Result.success()
    }
    companion object { const val CHANNEL_ID = "habit_reminders" }
}

class MainActivity : ComponentActivity() {
    private val vm: HabitViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val mode by vm.themeMode
            val dark = when (mode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(primary = Color(0xFF66BB6A))
                else lightColorScheme(primary = Color(0xFF4CAF50))
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
                    LaunchedEffect(Unit) { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                }
                AppRoot(vm)
            }
        }
    }
}

enum class Screen { MAIN, YEAR, ADD, SETTINGS }

@Composable
fun AppRoot(vm: HabitViewModel) {
    var screen by remember { mutableStateOf(Screen.MAIN) }
    var editing by remember { mutableStateOf<Habit?>(null) }
    val ctx = LocalContext.current
    when (screen) {
        Screen.MAIN -> MainScreen(vm,
            onAdd = { editing = null; screen = Screen.ADD },
            onYear = { screen = Screen.YEAR },
            onSettings = { screen = Screen.SETTINGS },
            onEdit = { editing = it; screen = Screen.ADD },
            onExport = { shareCsv(ctx, vm.exportCsv()) }
        )
        Screen.YEAR -> YearScreen(vm) { screen = Screen.MAIN }
        Screen.SETTINGS -> SettingsScreen(vm) { screen = Screen.MAIN }
        Screen.ADD -> AddEditScreen(editing,
            onSave = { n, g, d, hr, c ->
                if (editing == null) vm.addHabit(n, g, d, hr, c)
                else vm.updateHabit(editing!!.copy(name = n, goalPerYear = g, reminderDay = d, reminderHour = hr, colorValue = c))
                screen = Screen.MAIN
            },
            onCancel = { screen = Screen.MAIN }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: HabitViewModel, onAdd: () -> Unit, onYear: () -> Unit,
               onSettings: () -> Unit, onEdit: (Habit) -> Unit, onExport: () -> Unit) {
    val habits by vm.habits; val year by vm.viewYear; val month by vm.viewMonth
    var expandedId by remember { mutableStateOf<String?>(null) }
    val done = habits.count { it.isDoneIn(year, month) }
    val total = habits.size
    val pct = if (total > 0) done * 100 / total else 0

    Scaffold(
        topBar = { TopAppBar(title = { Text("Трекер задач") }, actions = {
            IconButton(onClick = onYear) { Icon(Icons.Default.CalendarMonth, "Сводка") }
            IconButton(onClick = onExport) { Icon(Icons.Default.Share, "Экспорт") }
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Настройки") }
        }) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text("Задача") }
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                IconButton(onClick = { vm.prevMonth() }) { Icon(Icons.Default.ChevronLeft, null) }
                val mn = LocalDate.of(year, month, 1).month.getDisplayName(TextStyle.FULL_STANDALONE, Locale("ru"))
                Text("${mn.replaceFirstChar { it.uppercase() }} $year", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = { vm.nextMonth() }) { Icon(Icons.Default.ChevronRight, null) }
            }
            if (total > 0) {
                Spacer(Modifier.height(8.dp))
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(12.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text("Прогресс за месяц", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text("$done из $total ($pct%)", fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                color = when { pct == 100 -> Color(0xFF4CAF50); pct >= 50 -> Color(0xFFFF9800); else -> Color(0xFFE53935) })
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().height(8.dp),
                            color = when { pct == 100 -> Color(0xFF4CAF50); pct >= 50 -> Color(0xFFFF9800); else -> Color(0xFFE53935) })
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (habits.isEmpty()) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("Нажмите «Задача», чтобы добавить", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(habits) { h ->
                        HabitCard(h, year, month, expandedId == h.id,
                            onToggle = { expandedId = if (expandedId == h.id) null else h.id },
                            onApply = { d, c -> vm.toggleDate(h.id, d, c) },
                            onRemove = { d -> vm.removeDate(h.id, d) },
                            onEdit = { onEdit(h) },
                            onDelete = { vm.deleteHabit(h.id) },
                            onPhotoChange = { path -> vm.setPhoto(h.id, path) })
                    }
                }
            }
        }
    }
}

@Composable
fun HabitCard(habit: Habit, year: Int, month: Int, expanded: Boolean,
              onToggle: () -> Unit, onApply: (LocalDate, String) -> Unit,
              onRemove: (LocalDate) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
              onPhotoChange: (String?) -> Unit) {
    val doneDate = habit.completedDateIn(year, month)
    val isDone = doneDate != null
    val today = LocalDate.now()
    val comment = doneDate?.let { habit.commentFor(it) } ?: ""
    val color = habitColor(habit.colorValue)
    var dialogDate by remember { mutableStateOf<LocalDate?>(null) }
    var photoDialog by remember { mutableStateOf(false) }
    val ctx = LocalContext.current

    // Для съёмки:
    var tempPhotoPath by remember { mutableStateOf<String?>(null) }
    val takePictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        if (success && tempPhotoPath != null) {
            onPhotoChange(tempPhotoPath)
        }
    }

    // Запрос разрешения CAMERA (на всякий случай, на старых Android)
    val cameraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            // повторно пробуем открыть камеру
            val newPath = createTempPhotoFile(ctx)
            tempPhotoPath = newPath
            takePictureLauncher.launch(
                FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", File(newPath))
            )
        }
    }

    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp), RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(if (isDone) color else Color(0xFFE53935)))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(habit.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    if (habit.goalPerYear > 0)
                        Text("Цель ${habit.goalPerYear} мес/год • выполнено ${habit.monthsDoneInYear(year)}",
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = onToggle) { Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null) }
                IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, null) }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, null, tint = Color(0xFFE53935)) }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (isDone) "✅ Выполнено ${doneDate!!.dayOfMonth} ${monthNameGen(month)}" +
                        if (comment.isNotBlank()) " — $comment" else ""
                else "❌ Не выполнено в этом месяце",
                fontSize = 14.sp, color = if (isDone) color else Color(0xFFE53935), fontWeight = FontWeight.Medium
            )
            if (expanded) {
                Spacer(Modifier.height(12.dp)); HorizontalDivider(); Spacer(Modifier.height(12.dp))
                CalendarGrid(year, month, doneDate?.dayOfMonth, today, color) { day ->
                    dialogDate = LocalDate.of(year, month, day)
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                // Блок фото
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (habit.photoPath != null) {
                        // Миниатюра
                        Box(
                            Modifier.size(64.dp).clip(RoundedCornerShape(8.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
                                .clickable { photoDialog = true }
                        ) {
                            val bmp = remember(habit.photoPath) {
                                try { BitmapFactory.decodeFile(habit.photoPath) } catch (e: Exception) { null }
                            }
                            if (bmp != null) {
                                Image(bitmap = bmp.asImageBitmap(), contentDescription = null,
                                    modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            } else {
                                Box(Modifier.fillMaxSize(), Alignment.Center) {
                                    Icon(Icons.Default.BrokenImage, null)
                                }
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    OutlinedButton(onClick = {
                        val needPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                        val path = createTempPhotoFile(ctx)
                        tempPhotoPath = path
                        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", File(path))
                        if (needPerm) {
                            cameraPermLauncher.launch(Manifest.permission.CAMERA)
                        } else {
                            takePictureLauncher.launch(uri)
                        }
                    }) {
                        Icon(Icons.Default.PhotoCamera, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (habit.photoPath == null) "Добавить фото" else "Заменить фото")
                    }
                    if (habit.photoPath != null) {
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { onPhotoChange(null) }) {
                            Text("Удалить", color = Color(0xFFE53935))
                        }
                    }
                }
            }
        }
    }

    // Диалог просмотра фото
    if (photoDialog && habit.photoPath != null) {
        val bmp = remember(habit.photoPath) {
            try { BitmapFactory.decodeFile(habit.photoPath) } catch (e: Exception) { null }
        }
        AlertDialog(
            onDismissRequest = { photoDialog = false },
            confirmButton = { TextButton(onClick = { photoDialog = false }) { Text("Закрыть") } },
            title = { Text(habit.name, fontSize = 16.sp) },
            text = {
                if (bmp != null) {
                    Image(bitmap = bmp.asImageBitmap(), contentDescription = null,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                        contentScale = ContentScale.Fit)
                } else {
                    Text("Не удалось загрузить фото")
                }
            }
        )
    }

    // Диалог комментария
    val d = dialogDate
    if (d != null) {
        val isThisMonth = d.year == year && d.monthValue == month
        val existing = isThisMonth && doneDate != null
        var text by remember(d) { mutableStateOf(if (existing && d == doneDate) habit.commentFor(d) else "") }
        AlertDialog(
            onDismissRequest = { dialogDate = null },
            title = { Text("Комментарий к ${d.dayOfMonth} ${monthNameGen(d.monthValue)}", fontSize = 16.sp) },
            text = {
                if (!isThisMonth) Text("Выбран день другого месяца.", fontSize = 12.sp)
                else {
                    Column {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text("Комментарий") },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 4
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("Например: «оплатил 5000 ₽»", fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {
                if (isThisMonth) TextButton(onClick = { onApply(d, text); dialogDate = null }) {
                    Text(if (existing && d == doneDate) "Сохранить" else "Отметить")
                }
            },
            dismissButton = {
                Row {
                    if (existing && d == doneDate) TextButton(onClick = { onRemove(d); dialogDate = null }) {
                        Text("Снять", color = Color(0xFFE53935))
                    }
                    TextButton(onClick = { dialogDate = null }) { Text("Отмена") }
                }
            }
        )
    }
}

fun createTempPhotoFile(ctx: Context): String {
    val dir = File(ctx.filesDir, "photos")
    if (!dir.exists()) dir.mkdirs()
    val f = File(dir, "photo_${System.currentTimeMillis()}.jpg")
    return f.absolutePath
}

fun monthNameGen(m: Int) = listOf("января","февраля","марта","апреля","мая","июня","июля","августа","сентября","октября","ноября","декабря")[m - 1]

@Composable
fun CalendarGrid(year: Int, month: Int, selectedDay: Int?, today: LocalDate,
                 habitColor: Color, onDayClick: (Int) -> Unit) {
    val ym = YearMonth.of(year, month)
    val dim = ym.lengthOfMonth()
    val first = ym.atDay(1).dayOfWeek.value
    val cells: List<Int?> = buildList {
        repeat(first - 1) { add(null) }; for (d in 1..dim) add(d); while (size % 7 != 0) add(null)
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            listOf("Пн","Вт","Ср","Чт","Пт","Сб","Вс").forEach {
                Text(it, Modifier.weight(1f), textAlign = TextAlign.Center, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.height(6.dp))
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { day ->
                    Box(Modifier.weight(1f).aspectRatio(1f), Alignment.Center) {
                        if (day != null) {
                            val sel = selectedDay == day
                            val isToday = today.year == year && today.monthValue == month && today.dayOfMonth == day
                            val future = LocalDate.of(year, month, day).isAfter(today)
                            Box(
                                Modifier.size(36.dp).clip(CircleShape)
                                    .background(when { sel -> habitColor; isToday -> habitColor.copy(alpha = 0.15f); else -> Color.Transparent })
                                    .then(if (isToday && !sel) Modifier.border(1.dp, habitColor, CircleShape) else Modifier)
                                    .clickable(enabled = !future) { onDayClick(day) },
                                Alignment.Center
                            ) {
                                Text(day.toString(), fontSize = 14.sp,
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                    color = when { sel -> Color.White; future -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f); else -> MaterialTheme.colorScheme.onSurface })
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEditScreen(initial: Habit?, onSave: (String, Int, Int, Int, Int) -> Unit, onCancel: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var goal by remember { mutableStateOf(initial?.goalPerYear ?: 0) }
    var remDay by remember { mutableStateOf(initial?.reminderDay ?: 0) }
    var remHour by remember { mutableStateOf(initial?.reminderHour ?: 9) }
    var color by remember { mutableStateOf(initial?.colorValue ?: HABIT_COLORS[0]) }

    Scaffold(topBar = {
        TopAppBar(title = { Text(if (initial == null) "Новая задача" else "Изменить") },
            navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.Default.Close, null) } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState())) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Название задачи") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Spacer(Modifier.height(16.dp))
            Text("🎨 Цвет задачи", fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                HABIT_COLORS.forEach { c ->
                    val sel = c == color
                    Box(Modifier.size(36.dp).clip(CircleShape).background(Color(c))
                        .then(if (sel) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                        .clickable { color = c }, Alignment.Center) {
                        if (sel) Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("🎯 Цель: месяцев в году", fontWeight = FontWeight.Medium)
            Text(if (goal == 0) "Без цели" else "$goal из 12", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(goal.toFloat(), { goal = it.toInt() }, valueRange = 0f..12f, steps = 11)
            Spacer(Modifier.height(16.dp))
            Text("🔔 День месяца", fontWeight = FontWeight.Medium)
            Text(if (remDay == 0) "Без напоминания" else "$remDay-го числа", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(remDay.toFloat(), { remDay = it.toInt() }, valueRange = 0f..28f, steps = 27)
            if (remDay > 0) {
                Spacer(Modifier.height(8.dp))
                Text("⏰ Время напоминания", fontWeight = FontWeight.Medium)
                Text(String.format("%02d:00", remHour), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
                Slider(remHour.toFloat(), { remHour = it.toInt() }, valueRange = 0f..23f, steps = 22)
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { onSave(name, goal, remDay, remHour, color) },
                enabled = name.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text("Сохранить") }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: HabitViewModel, onBack: () -> Unit) {
    val mode by vm.themeMode
    Scaffold(topBar = {
        TopAppBar(title = { Text("Настройки") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, null) } })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
            Text("🌙 Тема оформления", fontWeight = FontWeight.Medium, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            ThemeMode.values().forEach { m ->
                Row(Modifier.fillMaxWidth().clickable { vm.setTheme(m) }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = mode == m, onClick = { vm.setTheme(m) })
                    Spacer(Modifier.width(8.dp))
                    Text(when (m) { ThemeMode.LIGHT -> "Светлая"; ThemeMode.DARK -> "Тёмная"; ThemeMode.SYSTEM -> "Как в системе" }, fontSize = 16.sp)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YearScreen(vm: HabitViewModel, onBack: () -> Unit) {
    val habits by vm.habits
    var year by remember { mutableStateOf(LocalDate.now().year) }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Сводка за $year") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, null) } },
            actions = {
                IconButton(onClick = { year-- }) { Icon(Icons.Default.ChevronLeft, null) }
                IconButton(onClick = { year++ }) { Icon(Icons.Default.ChevronRight, null) }
            })
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
            if (habits.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("Нет задач", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else Row(Modifier.horizontalScroll(rememberScrollState())) {
                Column {
                    Row {
                        Text("Задача", Modifier.width(140.dp), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        listOf("Я","Ф","М","А","М","И","И","А","С","О","Н","Д").forEach {
                            Text(it, Modifier.width(28.dp), textAlign = TextAlign.Center, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Text("Итог", Modifier.width(60.dp), textAlign = TextAlign.Center, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    habits.forEach { h ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(h.name, Modifier.width(140.dp), fontSize = 13.sp, maxLines = 2)
                            (1..12).forEach { m ->
                                val d = h.isDoneIn(year, m)
                                Box(Modifier.width(28.dp).height(32.dp), Alignment.Center) {
                                    Text(if (d) "✓" else "·",
                                        color = if (d) habitColor(h.colorValue) else Color(0xFFBDBDBD),
                                        fontWeight = if (d) FontWeight.Bold else FontWeight.Normal, fontSize = 16.sp)
                                }
                            }
                            val dc = h.monthsDoneInYear(year)
                            val ok = h.goalPerYear > 0 && dc >= h.goalPerYear
                            Text("$dc/12", Modifier.width(60.dp), textAlign = TextAlign.Center, fontSize = 13.sp,
                                color = when { h.goalPerYear == 0 -> Color.Gray; ok -> Color(0xFF4CAF50); else -> Color(0xFFFFA000) },
                                fontWeight = FontWeight.Medium)
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    }
                }
            }
        }
    }
}

fun shareCsv(ctx: Context, csv: String) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Экспорт задач")
        putExtra(Intent.EXTRA_TEXT, csv)
    }
    ctx.startActivity(Intent.createChooser(i, "Поделиться CSV"))
}
