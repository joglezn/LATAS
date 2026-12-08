package android.content
// Just enough of Android for Synonyms.kt to compile on a PC (its load() is not used by the tests).
open class Context { val applicationContext: Context get() = this; val assets: AssetManager = AssetManager() }
class AssetManager { fun open(name: String): java.io.InputStream = java.io.FileInputStream("app/src/main/assets/$name") }
