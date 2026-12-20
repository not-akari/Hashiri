> [!IMPORTANT]
> **Hashiri moved to [github.com/Sumizuri/Hashiri](https://github.com/Sumizuri/Hashiri).** New code and issues happen there. This copy stays so older links keep working.

# Hashiri

Hashiri is an engine that runs sources in the Inkstone format.
It is a Kotlin Multiplatform library, made to be shared by apps.
Tsukuri, the source maker, is built on it.

Hashiri ships no sources and names no sites.

## What is inside

| Folder | What it does |
| --- | --- |
| `runtime` | Loads one source into its own QuickJS with the App API, cheerio and CryptoJS, and calls its methods. |
| `net` | Requests for sources: host rules, redirects, retries on 429 and 503, a short GET cache, pacing, and a record of every exchange. |
| `browser` | A real browser for `executeInWebView`, bot checks and requests made inside a page of a site. |
| `shape` | Checks that what a method gave back has the right fields. |
| `check` | Walks a source like an app would, and runs many sources at once, each alone with a time limit. |
| `repo` | Reads `versioning.json` and edits it as text, so a change gives a small diff. |

The app plugs its own parts in through `EngineOptions`: the network, the browser, saved values per source, settings and logs.

## Systems

The library builds for the JVM.

The browser helper in `webhelper` is a Rust program on the web view the system has:

| System | Web view | Tested |
| --- | --- | --- |
| Windows | WebView2 | Yes |
| Mac | WebKit | Not yet |
| Linux | WebKitGTK 4.1 | Not yet |

On Linux the build needs `libwebkit2gtk-4.1-dev`, `libgtk-3-dev` and `libsoup-3.0-dev`.
On a Mac a proxy is not passed to the helper yet, since that needs macOS 14.

## Use it

Put Hashiri next to your app and include it in `settings.gradle.kts`:

```kotlin
includeBuild("../hashiri")
```

Then depend on `com.notakari:hashiri`.

## The browser helper

`webhelper` is a small Rust program that opens hidden pages in the system web view. It is `hashiri-web.exe` on Windows and `hashiri-web` on Mac and Linux.
The app starts it when a source needs a browser and ends it when none has for a while.
It talks JSON over stdin and stdout, one object to a line.

An app applies `webhelper/helper.gradle.kts` to build it with cargo and copy it into its own build.
Without Rust the build skips it.

## GitHub build

`.github/workflows/build.yml` builds the engine, and the browser helper on Windows, Mac and Linux, on every push.
Each helper comes out as a file on the run.

## License

MIT. See [LICENSE](LICENSE).
