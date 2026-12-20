// The hidden browser of Hashiri, in the web view the system already has: WebView2 on Windows, WebKit on Mac and WebKitGTK on Linux. The app starts it when a source needs a browser and ends it when none has for a while, so the browser takes no memory the rest of the time. It is asked on standard input and answers on standard output, one JSON object to a line.
#![windows_subsystem = "windows"]

mod page;
#[cfg(not(windows))]
mod shared;

#[cfg(windows)]
#[path = "win.rs"]
mod os;
#[cfg(target_os = "macos")]
#[path = "mac.rs"]
mod os;
#[cfg(target_os = "linux")]
#[path = "gtk.rs"]
mod os;

use page::Page;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::io::{BufRead, Write};
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use wry::WebContext;

enum Note {
    Asked(Value),
    Ended,
}

// Writes one answer as a line, at once, since the app waits for it.
pub fn send(value: Value) {
    let mut out = std::io::stdout().lock();
    let _ = writeln!(out, "{value}");
    let _ = out.flush();
}

fn argument(name: &str) -> Option<String> {
    let args: Vec<String> = std::env::args().collect();
    args.iter().position(|a| a == name).and_then(|at| args.get(at + 1).cloned())
}

fn main() {
    // WebKitGTK draws blank pages on some graphics drivers unless this is set.
    #[cfg(target_os = "linux")]
    if std::env::var_os("WEBKIT_DISABLE_DMABUF_RENDERER").is_none() {
        std::env::set_var("WEBKIT_DISABLE_DMABUF_RENDERER", "1");
    }
    // Without a web view on the computer this only says why.
    if let Err(error) = wry::webview_version() {
        send(json!({ "error": format!("No web view is available: {error}") }));
        std::process::exit(3);
    }
    let profile = argument("--profile").map(std::path::PathBuf::from);
    let setup = os::setup(argument("--proxy").as_deref());
    #[allow(unused_mut)]
    let mut event_loop = EventLoopBuilder::<Note>::with_user_event().build();
    // The helper never shows in the Dock, only its windows when a person has to pass a check.
    #[cfg(target_os = "macos")]
    {
        use tao::platform::macos::{ActivationPolicy, EventLoopExtMacOS};
        event_loop.set_activation_policy(ActivationPolicy::Accessory);
    }
    let questions = event_loop.create_proxy();
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines() {
            let Ok(line) = line else { break };
            if let Ok(value) = serde_json::from_str::<Value>(&line) {
                if questions.send_event(Note::Asked(value)).is_err() {
                    return;
                }
            }
        }
        // The app is gone, so the helper goes too.
        let _ = questions.send_event(Note::Ended);
    });
    let context: &'static mut WebContext = Box::leak(Box::new(WebContext::new(profile)));
    let mut pages: HashMap<u64, Page> = HashMap::new();
    let mut next = 0u64;
    send(json!({ "ready": true, "engine": wry::webview_version().unwrap_or_default() }));
    event_loop.run(move |event, target, flow| {
        *flow = ControlFlow::Wait;
        match event {
            Event::UserEvent(Note::Ended) => *flow = ControlFlow::Exit,
            Event::UserEvent(Note::Asked(asked)) => {
                let id = asked.get("id").and_then(Value::as_u64).unwrap_or(0);
                let text = |name: &str| asked.get(name).and_then(Value::as_str).map(str::to_string);
                let page = asked.get("page").and_then(Value::as_u64);
                match asked.get("op").and_then(Value::as_str).unwrap_or("") {
                    "open" | "show" => {
                        let url = text("url");
                        match Page::open(target, context, url.as_deref(), &setup) {
                            Ok(opened) => {
                                next += 1;
                                pages.insert(next, opened);
                                send(json!({ "id": id, "page": next }));
                            }
                            Err(error) => send(json!({ "id": id, "error": error })),
                        }
                    }
                    "load" => match page.and_then(|p| pages.get(&p)) {
                        Some(found) => found.load(id, &text("url").unwrap_or_default(), text("html")),
                        None => send(json!({ "id": id, "error": "no such page" })),
                    },
                    "first" => match page.and_then(|p| pages.get(&p)) {
                        Some(found) => found.run_first(id, &text("script").unwrap_or_default()),
                        None => send(json!({ "id": id, "error": "no such page" })),
                    },
                    "eval" => match page.and_then(|p| pages.get(&p)) {
                        Some(found) => found.eval(id, &text("script").unwrap_or_default()),
                        None => send(json!({ "id": id, "error": "no such page" })),
                    },
                    "close" => {
                        if let Some(closed) = page.and_then(|p| pages.remove(&p)) {
                            if closed.shown {
                                send(json!({ "event": "closed", "page": page }));
                            }
                        }
                        send(json!({ "id": id }));
                    }
                    "quit" => *flow = ControlFlow::Exit,
                    _ => send(json!({ "id": id, "error": "unknown question" })),
                }
            }
            // A person closed the window of a check, which the app waits for.
            Event::WindowEvent { window_id, event: WindowEvent::CloseRequested, .. } => {
                let found = pages.iter().find(|(_, p)| p.window.id() == window_id).map(|(n, _)| *n);
                if let Some(number) = found {
                    pages.remove(&number);
                    send(json!({ "event": "closed", "page": number }));
                }
            }
            _ => {}
        }
    });
}
