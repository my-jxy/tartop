package com.wangzan101.mika.core.miniapp

import kotlinx.serialization.json.JsonPrimitive
import java.util.regex.PatternSyntaxException

/**
 * 逐条检查清单：返回的每条是一句英文，以出错处的路径开头（如 `actions.add.table: no table "entry"`），
 * 给造小应用的模型和导入界面直接看。空列表即通过。
 */
object ManifestCheck {
    /** 表名、列名、动作名、数据来源 id 共用的名字规则。 */
    private val NAME = Regex("^[a-z][a-z0-9_]{0,39}$")
    private val HH_MM = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
    private val FILTER_OPS = setOf("=", "!=", "<", "<=", ">", ">=", "like")
    private const val FILTER_FORM = "expected \"<column> <op>\" with op one of = != < <= > >= like"

    /** 运行时给每张表自动加的列，动作里可以引用。 */
    private val INTERNAL_COLUMNS = setOf("_id", "_created", "_updated", "_source")
    private val WRITE_KINDS = setOf(ActionKind.insert, ActionKind.update, ActionKind.delete)
    private val TABLE_KINDS = WRITE_KINDS + setOf(ActionKind.query, ActionKind.aggregate)

    /** 这些动作种类要先在 uses 里声明对应能力。 */
    internal val KIND_USES = mapOf(ActionKind.ai to "ai", ActionKind.ask_mika to "task", ActionKind.script to "script")
    private const val MIN_EVERY_MINUTES = 15
    private const val MAX_LIMIT = 1000

    /** [files] 是这一版包里的文件路径（相对版本目录），用来核对 ui 和脚本在不在。 */
    fun issues(m: MiniAppManifest, files: Set<String>): List<String> = buildList {
        if (m.schema != 1) add("schema: unsupported ${m.schema}")
        if (m.name.isBlank()) add("name: empty")
        if (m.lib != 1) add("lib: unsupported ${m.lib}")
        m.uses.filter { it !in KNOWN_USES }.forEach { add("uses: unknown \"$it\"") }
        if (m.ui !in files) add("ui: missing ${m.ui}")
        m.tables.forEach { (name, table) -> checkTable(m, name, table) }
        m.actions.forEach { (name, action) -> checkAction(m, name, action, files) }
        val seen = mutableSetOf<String>()
        m.feeds.forEach { feed ->
            checkFeed(m, feed)
            if (!seen.add(feed.id)) add("feeds.${feed.id}.id: duplicate")
        }
    }

    private fun MutableList<String>.checkTable(m: MiniAppManifest, name: String, table: TableDecl) {
        val at = "tables.$name"
        if (!NAME.matches(name)) add("$at: bad name")
        if (table.columns.isEmpty()) add("$at.columns: no columns")
        table.columns.forEach { (col, decl) ->
            val c = "$at.columns.$col"
            if (!NAME.matches(col)) add("$c: bad name")
            if (decl.type == ColType.ref) when {
                decl.ref == null -> add("$c.ref: required for ref")
                decl.ref !in m.tables -> add("$c.ref: no table \"${decl.ref}\"")
            }
            if (decl.type == ColType.enum) {
                if (decl.values.isEmpty()) add("$c.values: enum needs values")
                else if (decl.default != null && (decl.default as? JsonPrimitive)?.takeIf { it.isString }?.content !in decl.values) {
                    add("$c.default: not one of values")
                }
            }
        }
    }

    private fun MutableList<String>.checkAction(m: MiniAppManifest, name: String, a: ActionDecl, files: Set<String>) {
        val at = "actions.$name"
        if (!NAME.matches(name)) add("$at: bad name")
        KIND_USES[a.kind]?.let { use -> if (use !in m.uses) add("$at.kind: needs uses \"$use\"") }
        if (a.kind in TABLE_KINDS) {
            val table = a.table?.let { m.tables[it] }
            when {
                a.table == null -> add("$at.table: required for ${a.kind}")
                table == null -> add("$at.table: no table \"${a.table}\"")
                else -> checkColumns(at, a, table.columns.keys + INTERNAL_COLUMNS)
            }
        }
        if (a.limit != null && a.limit !in 1..MAX_LIMIT) add("$at.limit: must be 1..$MAX_LIMIT")
        if (a.kind == ActionKind.ask_mika && a.goal.isNullOrBlank()) add("$at.goal: required for ask_mika")
        if (a.kind == ActionKind.ai && a.prompt.isNullOrBlank()) add("$at.prompt: required for ai")
        // 模板只能引用这次调用的参数（设计稿 §7.1）：引用到的都得写进 params
        listOfNotNull(a.goal?.takeIf { a.kind == ActionKind.ask_mika }?.let { "goal" to it }, a.prompt?.takeIf { a.kind == ActionKind.ai }?.let { "prompt" to it })
            .forEach { (field, template) ->
                templateParams(template).filter { it !in a.params.orEmpty() }
                    .forEach { add("$at.$field: placeholder {{$it}} is not a declared param of $name") }
            }
        a.then?.let { writeActionIssue(m, it) }?.let { add("$at.then: $it") }
        if (a.kind == ActionKind.script) when {
            a.file == null -> add("$at.file: required for script")
            a.file !in files -> add("$at.file: missing ${a.file}")
        }
        a.writes.filter { writeActionIssue(m, it) != null }.forEach { add("$at.writes: \"$it\" is not a write action") }
    }

    /** 动作里引用到的列都要在表里（含内部列）；filters 的值是「列 比较符」。 */
    private fun MutableList<String>.checkColumns(at: String, a: ActionDecl, known: Set<String>) {
        fun refs(field: String, cols: List<String>) = cols.filter { it !in known }.forEach { add("$at.$field: no column \"$it\"") }
        refs("params", a.params.orEmpty())
        a.filters.forEach { (param, expr) ->
            val parts = expr.trim().split(Regex("\\s+"))
            when {
                parts.size != 2 || parts[1] !in FILTER_OPS -> add("$at.filters.$param: $FILTER_FORM")
                parts[0] !in known -> add("$at.filters.$param: no column \"${parts[0]}\"")
            }
        }
        a.orderBy?.let { order ->
            val parts = order.trim().split(Regex("\\s+"))
            when {
                parts.size !in 1..2 || (parts.size == 2 && parts[1] !in setOf("asc", "desc")) -> add("$at.orderBy: expected \"<column> [asc|desc]\"")
                parts[0] !in known -> add("$at.orderBy: no column \"${parts[0]}\"")
            }
        }
        refs("groupBy", a.groupBy)
        refs("sum", a.sum)
        refs("avg", a.avg)
        refs("min", a.min)
        refs("max", a.max)
    }

    /** [name] 不是一个写动作时说明原因，是则为 null。 */
    private fun writeActionIssue(m: MiniAppManifest, name: String): String? {
        val target = m.actions[name] ?: return "no action \"$name\""
        return if (target.kind in WRITE_KINDS) null else "not a write action"
    }

    private fun MutableList<String>.checkFeed(m: MiniAppManifest, f: FeedDecl) {
        val at = "feeds.${f.id}"
        if (!NAME.matches(f.id)) add("$at.id: bad name")
        val on = f.on
        val kinds = listOfNotNull(on.schedule?.let { "schedule" }, on.webCheck?.let { "webCheck" }, on.notification?.let { "notification" })
        if (kinds.size != 1) add("$at.on: needs exactly one of schedule, webCheck, notification")
        on.schedule?.let { s ->
            val p = "$at.on.schedule"
            if (s.everyMinutes == null && s.dailyAt.isEmpty()) add("$p: needs everyMinutes or dailyAt")
            if (s.everyMinutes != null && s.everyMinutes < MIN_EVERY_MINUTES) add("$p.everyMinutes: must be at least $MIN_EVERY_MINUTES")
            s.dailyAt.filter { !HH_MM.matches(it) }.forEach { add("$p.dailyAt: \"$it\" is not HH:mm") }
            s.weekdays.filter { it !in 1..7 }.forEach { add("$p.weekdays: $it is not 1..7") }
        }
        on.webCheck?.let { w ->
            if (w.everyMinutes < MIN_EVERY_MINUTES) add("$at.on.webCheck.everyMinutes: must be at least $MIN_EVERY_MINUTES")
        }
        on.notification?.let { n ->
            try { Regex(n.match) } catch (_: PatternSyntaxException) { add("$at.on.notification.match: bad regex") }
        }
        // 定时、网页条件由无人在场的 Run 去取，得告诉它去办什么
        kinds.filter { it != "notification" }.forEach { if (f.goal.isNullOrBlank()) add("$at.goal: required for $it") }
        val issue = writeActionIssue(m, f.then)
        if (issue != null) add("$at.then: $issue")
        else m.actions.getValue(f.then).table?.let { m.tables[it] }?.let { table ->
            f.fill.keys.filter { it !in table.columns.keys + INTERNAL_COLUMNS }.forEach { add("$at.fill: no column \"$it\"") }
        }
        if (f.ai && "ai" !in m.uses) add("$at.ai: needs uses \"ai\"")
    }
}
