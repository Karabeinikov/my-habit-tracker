package com.example.habittracker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.work.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

// ============================================================
// МОДЕЛЬ
// ============================================================
data class Habit(
    val id: String,
    val name: String,
    val goalPerYear: Int = 0,
    val reminderDay: Int = 0,
    val comments: Map<String, String> = emptyMap()
) {
    fun completedDateIn(year: Int, month: Int): LocalDate? =
        comments.keys.map { LocalDate.parse(it) }
            .firstOrNull { it.year == year && it.monthValue == month }

    fun isDoneIn(year: Int, month: Int) = completedDateIn(year, month) != null
    fun commentFor(date: LocalDate) = comments[date.toString()] ?: ""
    fun monthsDoneInYear(year: Int) = (1..12).count { isDoneIn(year, it) }
}

// ============================================================
// РЕПОЗИТОРИЙ
// ============================================================
class HabitRepository(context: Context) {
    private val prefs = context.getSharedPreferences("habits", Context.MODE_PRIVATE)

    fun loadHabits(): List<Habit> {
        val raw = prefs.getString("data", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            val co = obj.optJSONObject("comments") ?: JSONObject()
            val comments = mutableMapOf<String, String>()
            co.keys().forEach { k -> comments[k] = co.getString(k) }
            Habit(
                id = obj.getString("id"),
                name = obj.getString("name"),
                goalPerYear = obj.optInt("goal", 0),
                reminderDay = obj.optInt("reminderDay", 0),
                comments = comments
            )
        }
    }

    fun saveHabits(habits: List<Habit>) {
        val arr = JSONArray()
        habits.forEach { h ->
            val obj = JSONObject()
            obj.put("id", h.id)
            obj.put("name", h.name)
            obj.put("goal", h.goalPerYear)
            obj.put("reminderDay", h.reminderDay)
            val co = JSONObject()
            h.comments.forEach { (k, v) -> co.put(k, v) }
            obj.put("comments", co)
            arr.put(obj)
        }
        prefs.edit().putString("data", arr.toString()).apply()
    }
}

// ============================================================
// VIEWMODEL
// ============================================================
class HabitViewModel(app: android.app.Application) : AndroidViewModel(app) {
    private val repo = HabitRepository(app)
    val habits = mutableStateOf<List<Habit>>(emptyList())
    val viewYear = mutableStateOf(LocalDate.now().year)
    val viewMonth = mutableStateOf(LocalDate.now().monthValue)

    init {
        habits.value = repo.loadHabits()
        rescheduleAllReminders()
    }

    fun addHabit(name: String, goal: Int, reminderDay: Int) {
        if (name.isBlank()) return
        habits.value = habits.value + Habit(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            goalPerYear = goal.coerceIn(0, 12),
            reminderDay = reminderDay.coerceIn(0, 28)
        )
        persist(); rescheduleAllReminders()
    }

    fun updateHabit(habit: Habit) {
        habits.value = habits.value.map { if (it.id == habit.id) habit else it }
        persist(); rescheduleAllReminders()
    }

    fun deleteHabit(id: String) {
        habits.value = habits.value.filter { it.id != id }
        persist(); ReminderScheduler.cancel(getApplication(), id)
    }

    /**
     * Поставить/снять отметку на дату с комментарием.
     * Задача выполняется раз в месяц: отметка на другой день переносится.
     */
    fun toggleDate(habitId: String, date: LocalDate, comment: String = "") {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            val d = date.toString()
            val sameDay = h.comments.containsKey(d)
            val otherMonths = h.comments.filterKeys { s ->
                val ld = LocalDate.parse(s)
                !(ld.year == date.year && ld.monthValue == date.monthValue)
            }.toMutableMap()
            val newComments = if (sameDay) otherMonths
            else otherMonths.apply { put(d, comment) }
            h.copy(comments = newComments)
        }
        persist()
    }

    /** Снять отметку с даты */
    fun removeDate(habitId: String, date: LocalDate) {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            h.copy(comments = h.comments - date.toString())
        }
        persist()
    }

    /** Изменить только комментарий у существующей отметки */
    fun setComment(habitId: String, date: LocalDate, comment: String) {
        habits.value = habits.value.map { h ->
            if (h.id != habitId) return@map h
            val d = date.toString()
            if (!h.comments.containsKey(d)) return@map h
            h.copy(comments = h.comments + (d to comment))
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
        if (s.contains(';') || s.contains('\n') || s.contains('"'))
            "\"${s.replace("\"", "\"\"")}\"" else s

    private fun rescheduleAllReminders() =
        habits.value.forEach { ReminderScheduler.schedule(getApplication(), it) }

    private fun persist() = repo.saveHabits(habits.value)
}

// ============================================================
// НАПОМИНАНИЯ
// ============================================================
object ReminderScheduler {
    private const val TAG = "habit_reminder"

    fun schedule(app: android.app.Application, habit: Habit) {
        cancel(app, habit.id)
        if (habit.reminderDay <= 0) return
        val now = LocalDate.now()
        var next = LocalDate.of(now.year, now.monthValue, habit.reminderDay)
        if (!next.isAfter(now)) next = next.plusMonths(1)
        val delayDays = ChronoUnit.DAYS.between(now, next)
        val initialDelay = TimeUnit.DAYS.toMillis(delayDays) + TimeUnit.HOURS.toMillis(9)
        val data = workDataOf("habit_id" to habit.id, "habit_name" to habit.name)
        val req = PeriodicWorkRequestBuilder<ReminderWorker>(31, TimeUnit.DAYS)
            .setInitialDelay(initialDelay, TimeUnit.MILLISECONDS)
            .setInputData(data)
            .addTag(TAG).addTag("habit_${habit.id}").build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(
            "reminder_${habit.id}", ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req)
    }

    fun cancel(app: android.app.Application, habitId: String) {
        WorkManager.getInstance(app).cancelAllWorkByTag("habit_$habitId")
    }
}

class ReminderWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val name = inputData.getString("habit_name") ?: "Задача"
        val id = inputData.getString("habit_id") ?: "0"
        createChannel(); sendNotification(name, id)
        return Result.success()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Напоминания о задачах",
                NotificationManager.IMPORTANCE_HIGH
            )
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun sendNotification(name: String, id: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val ok = ContextCompat.checkSelfPermission(
                applicationContext, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!ok) return
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Напоминание")
            .setContentText("Пора выполнить: $name")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true).build()
        NotificationManagerCompat.from(applicationContext).notify(id.hashCode(), n)
    }

    companion object { const val CHANNEL_ID = "habit_reminders" }
}

// ============================================================
// ACTIVITY + UI
// ============================================================
class MainActivity : ComponentActivity() {
    private val vm: HabitViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF4CAF50))) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val launcher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) {}
                    LaunchedEffect(Unit) {
                        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                AppRoot(vm)
            }
        }
    }
}

enum class Screen { MAIN, YEAR, ADD }

@Composable
fun AppRoot(vm: HabitViewModel) {
    var screen by remember { mutableStateOf(Screen.MAIN) }
    var editing by remember { mutableStateOf<Habit?>(null) }
    val context = LocalContext.current
    when (screen) {
        Screen.MAIN -> MainScreen(
            vm,
            onAdd = { editing = null; screen = Screen.ADD },
            onYear = { screen = Screen.YEAR },
            onEdit = { editing = it; screen = Screen.ADD },
            onExport = { shareCsv(context, vm.exportCsv()) }
        )
        Screen.YEAR -> YearScreen(vm, onBack = { screen = Screen.MAIN })
        Screen.ADD -> AddEditScreen(
            editing,
            onSave = { n, g, d ->
                if (editing == null) vm.addHabit(n, g, d)
                else vm.updateHabit(editing!!.copy(name = n, goalPerYear = g, reminderDay = d))
                screen = Screen.MAIN
            },
            onCancel = { screen = Screen.MAIN }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    vm: HabitViewModel, onAdd: () -> Unit, onYear: () -> Unit,
    onEdit: (Habit) -> Unit, onExport: () -> Unit
) {
    val habits by vm.habits
    val year by vm.viewYear
    val month by vm.viewMonth
    var expandedId by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Трекер задач") },
                actions = {
                    IconButton(onClick = onYear) { Icon(Icons.Default.CalendarMonth, "Сводка") }
                    IconButton(onClick = onExport) { Icon(Icons.Default.Share, "Экспорт") }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text("Задача") }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).padding(16.dp).fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { vm.prevMonth() }) { Icon(Icons.Default.ChevronLeft, null) }
                val mn = LocalDate.of(year, month, 1).month
                    .getDisplayName(TextStyle.FULL_STANDALONE, Locale("ru"))
                Text("${mn.replaceFirstChar { it.uppercase() }} $year",
                    fontSize = 20.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = { vm.nextMonth() }) { Icon(Icons.Default.ChevronRight, null) }
            }
            Spacer(Modifier.height(8.dp))
            if (habits.isEmpty()) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("Нажмите «Задача», чтобы добавить", color = Color.Gray)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(habits) { h ->
                        HabitCard(h, year, month, expandedId == h.id,
                            onToggle = { expandedId = if (expandedId == h.id) null else h.id },
                            onDateClick = { d ->
                                // сюда придёт дата из календаря; комментарий запрашивается в диалоге
                            },
                            onApplyComment = { d, c -> vm.toggleDate(h.id, d, c) },
                            onRemoveComment = { d -> vm.removeDate(h.id, d) },
                            onEdit = { onEdit(h) },
                            onDelete = { vm.deleteHabit(h.id) })
                    }
                }
            }
        }
    }
}

/**
 * Карточка задачи.
 * Внутри держит состояние диалога комментария для календаря.
 */
@Composable
fun HabitCard(
    habit: Habit, year: Int, month: Int, expanded: Boolean,
    onToggle: () -> Unit,
    onDateClick: (LocalDate) -> Unit, // не используется, оставлен для совместимости
    onApplyComment: (LocalDate, String) -> Unit,
    onRemoveComment: (LocalDate) -> Unit,
    onEdit: () -> Unit, onDelete: () -> Unit
) {
    val doneDate = habit.completedDateIn(year, month)
    val isDone = doneDate != null
    val today = LocalDate.now()
    val comment = doneDate?.let { habit.commentFor(it) } ?: ""

    // Состояние диалога: null = закрыт, иначе дата, для которой открыт
    var dialogDate by remember { mutableStateOf<LocalDate?>(null) }

    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp), RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).clip(CircleShape)
                    .background(if (isDone) Color(0xFF4CAF50) else Color(0xFFE53935)))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(habit.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    if (habit.goalPerYear > 0)
                        Text("Цель ${habit.goalPerYear} мес/год • выполнено ${habit.monthsDoneInYear(year)}",
                            fontSize = 11.sp, color = Color.Gray)
                }
                IconButton(onClick = onToggle) {
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                }
                IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, null) }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, null, tint = Color(0xFFE53935))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (isDone) "✅ Выполнено ${doneDate!!.dayOfMonth} ${monthNameGen(month)}" +
                        if (comment.isNotBlank()) " — $comment" else ""
                else "❌ Не выполнено в этом месяце",
                fontSize = 14.sp,
                color = if (isDone) Color(0xFF4CAF50) else Color(0xFFE53935),
                fontWeight = FontWeight.Medium
            )
            if (expanded) {
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                CalendarGrid(
                    year = year,
                    month = month,
                    selectedDay = doneDate?.dayOfMonth,
                    today = today,
                    onDayClick = { day ->
                        // Открываем диалог комментария для выбранного дня
                        dialogDate = LocalDate.of(year, month, day)
                    }
                )
            }
        }
    }

    // ---- Диалог комментария ----
    val d = dialogDate
    if (d != null) {
        val alreadyDone = habit.commentFor(d)
        val isThisMonth = d.year == year && d.monthValue == month
        val existingThisMonth = isThisMonth && doneDate != null

        var text by remember(d) {
            mutableStateOf(
                if (existingThisMonth && d == doneDate) alreadyDone else ""
            )
        }

        AlertDialog(
            onDismissRequest = { dialogDate = null },
            title = {
                Text(
                    "Комментарий к ${d.dayOfMonth} ${monthNameGen(d.monthValue)}",
                    fontSize = 16.sp
                )
            },
            text = {
                Column {
                    if (!isThisMonth) {
                        Text("Выбран день другого месяца — отметьте его через календарь этого месяца.",
                            fontSize = 12.sp, color = Color.Gray)
                    } else {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text("Комментарий (необязательно)") },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 4
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("Например: «оплатил 5000 ₽», «бегал 5 км»",
                            fontSize = 11.sp, color = Color.Gray)
                    }
                }
            },
            confirmButton = {
                if (isThisMonth) {
                    if (existingThisMonth && d == doneDate) {
                        // Уже отмечено — сохранить изменённый комментарий
                        TextButton(onClick = {
                            onApplyComment(d, text)
                            dialogDate = null
                        }) { Text("Сохранить") }
                    } else {
                        // Новый день — отметить (с комментарием)
                        TextButton(onClick = {
                            onApplyComment(d, text)
                            dialogDate = null
                        }) { Text("Отметить") }
                    }
                }
            },
            dismissButton = {
                Row {
                    if (existingThisMonth && d == doneDate) {
                        TextButton(onClick = {
                            onRemoveComment(d)
                            dialogDate = null
                        }) { Text("Снять отметку", color = Color(0xFFE53935)) }
                    }
                    TextButton(onClick = { dialogDate = null }) { Text("Отмена") }
                }
            }
        )
    }
}

fun monthNameGen(month: Int) = listOf(
    "января","февраля","марта","апреля","мая","июня",
    "июля","августа","сентября","октября","ноября","декабря"
)[month - 1]

@Composable
fun CalendarGrid(year: Int, month: Int, selectedDay: Int?,
                 today: LocalDate, onDayClick: (Int) -> Unit) {
    val ym = YearMonth.of(year, month)
    val daysInMonth = ym.lengthOfMonth()
    val firstDow = ym.atDay(1).dayOfWeek.value
    val cells: List<Int?> = buildList {
        repeat(firstDow - 1) { add(null) }
        for (d in 1..daysInMonth) add(d)
        while (size % 7 != 0) add(null)
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            listOf("Пн","Вт","Ср","Чт","Пт","Сб","Вс").forEach { lbl ->
                Text(lbl, Modifier.weight(1f), textAlign = TextAlign.Center,
                    fontSize = 12.sp, color = Color.Gray, fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.height(6.dp))
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { day ->
                    Box(Modifier.weight(1f).aspectRatio(1f), Alignment.Center) {
                        if (day != null) {
                            val sel = selectedDay == day
                            val isToday = today.year == year && today.monthValue == month
                                    && today.dayOfMonth == day
                            val future = LocalDate.of(year, month, day).isAfter(today)
                            Box(
                                Modifier.size(36.dp).clip(CircleShape)
                                    .background(when {
                                        sel -> Color(0xFF4CAF50)
                                        isToday -> Color(0xFFE8F5E9)
                                        else -> Color.Transparent
                                    })
                                    .then(if (isToday && !sel)
                                        Modifier.border(1.dp, Color(0xFF4CAF50), CircleShape)
                                    else Modifier)
                                    .clickable(enabled = !future) { onDayClick(day) },
                                Alignment.Center
                            ) {
                                Text(day.toString(), fontSize = 14.sp,
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                    color = when {
                                        sel -> Color.White
                                        future -> Color(0xFFBDBDBD)
                                        else -> Color.Black
                                    })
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
fun AddEditScreen(initial: Habit?, onSave: (String, Int, Int) -> Unit, onCancel: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var goal by remember { mutableStateOf(initial?.goalPerYear ?: 0) }
    var remDay by remember { mutableStateOf(initial?.reminderDay ?: 0) }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(if (initial == null) "Новая задача" else "Изменить") },
            navigationIcon = {
                IconButton(onClick = onCancel) { Icon(Icons.Default.Close, null) }
            })
    }) { p ->
        Column(Modifier.padding(p).padding(16.dp).fillMaxSize()) {
            OutlinedTextField(name, { name = it }, label = { Text("Название задачи") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Spacer(Modifier.height(16.dp))
            Text("🎯 Цель: месяцев в году", fontWeight = FontWeight.Medium)
            Text(if (goal == 0) "Без цели" else "$goal из 12", color = Color.Gray)
            Slider(goal.toFloat(), { goal = it.toInt() }, valueRange = 0f..12f, steps = 11)
            Spacer(Modifier.height(16.dp))
            Text("🔔 Напоминание: день месяца", fontWeight = FontWeight.Medium)
            Text(if (remDay == 0) "Без напоминания" else "$remDay-го, 9:00", color = Color.Gray)
            Slider(remDay.toFloat(), { remDay = it.toInt() }, valueRange = 0f..28f, steps = 27)
            Spacer(Modifier.weight(1f))
            Button({ onSave(name, goal, remDay) },
                enabled = name.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Сохранить") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YearScreen(vm: HabitViewModel, onBack: () -> Unit) {
    val habits by vm.habits
    var year by remember { mutableStateOf(LocalDate.now().year) }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Сводка за $year") },
            navigationIcon = { IconButton(onBack) { Icon(Icons.Default.ArrowBack, null) } },
            actions = {
                IconButton({ year-- }) { Icon(Icons.Default.ChevronLeft, null) }
                IconButton({ year++ }) { Icon(Icons.Default.ChevronRight, null) }
            })
    }) { p ->
        Column(Modifier.padding(p).padding(16.dp).fillMaxSize()) {
            if (habits.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("Нет задач", color = Color.Gray)
            } else Row(Modifier.horizontalScroll(rememberScrollState())) {
                Column {
                    Row {
                        Text("Задача", Modifier.width(140.dp), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        listOf("Я","Ф","М","А","М","И","И","А","С","О","Н","Д").forEach {
                            Text(it, Modifier.width(28.dp), textAlign = TextAlign.Center,
                                fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Text("Итог", Modifier.width(60.dp), textAlign = TextAlign.Center,
                            fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    habits.forEach { h ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(h.name, Modifier.width(140.dp), fontSize = 13.sp, maxLines = 2)
                            (1..12).forEach { m ->
                                val done = h.isDoneIn(year, m)
                                Box(Modifier.width(28.dp).height(32.dp), Alignment.Center) {
                                    Text(if (done) "✓" else "·",
                                        color = if (done) Color(0xFF4CAF50) else Color(0xFFBDBDBD),
                                        fontWeight = if (done) FontWeight.Bold else FontWeight.Normal,
                                        fontSize = 16.sp)
                                }
                            }
                            val dc = h.monthsDoneInYear(year)
                            val ok = h.goalPerYear > 0 && dc >= h.goalPerYear
                            Text("$dc/12", Modifier.width(60.dp), textAlign = TextAlign.Center,
                                fontSize = 13.sp,
                                color = when {
                                    h.goalPerYear == 0 -> Color.Gray
                                    ok -> Color(0xFF4CAF50)
                                    else -> Color(0xFFFFA000)
                                },
                                fontWeight = FontWeight.Medium)
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    }
                }
            }
        }
    }
}

fun shareCsv(context: Context, csv: String) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Экспорт задач")
        putExtra(Intent.EXTRA_TEXT, csv)
    }
    context.startActivity(Intent.createChooser(i, "Поделиться CSV"))
}
