package io.github.inobody92.sillon

import org.json.JSONArray
import org.json.JSONObject

/**
 * Makes a response of Audio Station publishable: every text is replaced, unless it is known to be harmless. Paths keep
 * their depth, and a title that is only a file's name stays recognizable. Same placeholders as dsm-client's
 * `tools/capture`.
 */
class Redactor {
    private val counts = HashMap<String, Int>()
    private val dirs = HashMap<String, String>()
    private val files = HashMap<String, String>()
    private val texts = HashMap<String, String>()

    fun redact(json: JSONObject): JSONObject {
        val out = JSONObject()
        val path = json.opt("path") as? String
        val title = json.opt("title") as? String
        for (key in json.keys()) {
            val value = json.get(key)
            out.put(
                key,
                when {
                    key == "path" && !path.isNullOrEmpty() -> path(path, isDir(json))
                    key == "title" && !title.isNullOrEmpty() && !path.isNullOrEmpty() -> title(title, path, isDir(json))
                    else -> value(key, value)
                },
            )
        }
        return out
    }

    private fun value(key: String, value: Any): Any = when (value) {
        is JSONObject -> redact(value)
        is JSONArray -> JSONArray().also { out -> for (i in 0 until value.length()) out.put(value(key, value.get(i))) }
        is String -> if (value.isEmpty() || (key == "id" && ID.matches(value)) || (key in KEPT && WORD.matches(value))) value else text(key, value)
        else -> value
    }

    private fun isDir(json: JSONObject) = json.optString("type") == "folder" || json.optString("id").startsWith("dir_")

    private fun title(title: String, path: String, isDir: Boolean): String {
        val name = path.trimEnd('/').substringAfterLast('/')
        val shown = path(path, isDir).trimEnd('/').substringAfterLast('/')
        return when {
            title == name -> shown
            !isDir && title == EXTENSION.replace(name, "") -> EXTENSION.replace(shown, "")
            else -> text("title", title)
        }
    }

    private fun path(path: String, isDir: Boolean): String {
        val end = if (path.endsWith('/')) "/" else ""
        val parts = path.trimEnd('/').split('/')
        return parts.mapIndexed { i, part ->
            when {
                part.isEmpty() -> part
                i == parts.lastIndex && !isDir -> {
                    val extension = EXTENSION.find(part)?.value.orEmpty()
                    files.getOrPut(path.removeSuffix(extension)) { next("FILE") } + extension
                }
                // The names every NAS has. After "homes" comes an account.
                part in DSM_FOLDERS && parts.getOrNull(i - 1) != "homes" -> part
                else -> dirs.getOrPut(part) { next("DIR") }
            }
        }.joinToString("/") + end
    }

    private fun text(key: String, value: String): String {
        val kind = if (NAME.matches(key)) key.uppercase() else "TEXT"
        return texts.getOrPut(value) { next(kind) }
    }

    private fun next(kind: String): String {
        val n = (counts[kind] ?: 0) + 1
        counts[kind] = n
        return "REDACTED-LIB_$kind-$n"
    }

    private companion object {
        val ID = Regex("""(dir|music)_\d+""")
        val KEPT = setOf("type", "codec", "container")
        val WORD = Regex("""[A-Za-z0-9_]{1,12}""")
        val NAME = Regex("""[a-z_]{1,20}""")
        val EXTENSION = Regex("""\.[A-Za-z0-9]{2,5}$""")
        val DSM_FOLDERS = setOf("music", "homes")
    }
}
