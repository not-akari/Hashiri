// Builds the browser helper with cargo and puts it in build/webhelper of the app that applies this file. On Windows the WebView2 loader it needs goes with it. Skipped when cargo is missing.
val webHelperDir = file("${buildscript.sourceFile!!.parentFile}")
val helperOut = layout.buildDirectory.dir("webhelper")
val onWindows = System.getProperty("os.name").lowercase().contains("win")
val exe = if (onWindows) ".exe" else ""
val helperFile = File(webHelperDir, "target/release/hashiri-web$exe")
val cargo = providers.gradleProperty("cargo").orNull
    ?: File(System.getProperty("user.home"), ".cargo/bin/cargo$exe").takeIf { it.isFile }?.absolutePath
    ?: System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "cargo$exe") }.firstOrNull { it.isFile }?.absolutePath
val buildWebHelper = tasks.register<Exec>("buildWebHelper") {
    inputs.dir(File(webHelperDir, "src"))
    inputs.files(File(webHelperDir, "Cargo.toml"), File(webHelperDir, "Cargo.lock"))
    outputs.file(helperFile)
    onlyIf { cargo != null }
    workingDir(webHelperDir)
    // The MinGW that comes with Rust has no assembler, so a build with it takes the one kept beside Rust, when there is one.
    val tools = File(System.getProperty("user.home"), ".rust-tools/binutils/ucrt64/bin")
    if (onWindows && tools.isDirectory) environment("PATH", tools.path + File.pathSeparator + System.getenv("PATH"))
    executable(cargo ?: "cargo")
    args("build", "--release", "--locked")
}
tasks.register<Copy>("copyWebHelper") {
    dependsOn(buildWebHelper)
    onlyIf { cargo != null }
    from(helperFile)
    if (onWindows) {
        from(fileTree(File(webHelperDir, "target/release/build")) { include("webview2-com-sys*/**/out/x64/WebView2Loader.dll") }) {
            eachFile { path = name }
        }
    }
    includeEmptyDirs = false
    into(helperOut)
}
