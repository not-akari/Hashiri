// One page of the helper: a window of its own with a web view in it, and the hooks that tell the app when a page loaded, answer a page with markup the app gave, and run a script before the page's own.
use crate::os;
use crate::send;
use serde_json::json;
use std::cell::RefCell;
use std::rc::Rc;
use tao::dpi::LogicalSize;
use tao::event_loop::EventLoopWindowTarget;
use tao::window::{Window, WindowBuilder};
use wry::{WebContext, WebView, WebViewBuilder};

pub struct Page {
    pub window: Window,
    pub webview: WebView,
    // The command to answer when the page that is loading finishes.
    pub loading: Rc<RefCell<Option<u64>>>,
    // Markup to answer the next request for this address with, so it runs there with the cookies of the site.
    pub markup: Rc<RefCell<Option<(String, String)>>>,
    // What this system keeps of the script that runs before the page's own, so a new one takes its place.
    pub first: RefCell<os::First>,
    // True for the window a person sees.
    pub shown: bool,
}

impl Page {
    // Every page takes the same switches, since the engine of the profile starts with those of its first page.
    pub fn open<T>(target: &EventLoopWindowTarget<T>, context: &mut WebContext, url: Option<&str>, setup: &os::Setup) -> Result<Page, String> {
        let shown = url.is_some();
        let host = url.map(|u| u.split("://").nth(1).unwrap_or(u).split('/').next().unwrap_or(u).to_string());
        let builder = WindowBuilder::new()
            .with_title(host.unwrap_or_else(|| "Hashiri".into()))
            .with_inner_size(LogicalSize::new(if shown { 1000.0 } else { 1280.0 }, if shown { 760.0 } else { 800.0 }))
            .with_visible(shown);
        let window = os::window(builder, shown).build(target).map_err(|e| e.to_string())?;
        let loading = Rc::new(RefCell::new(None));
        let mut builder = WebViewBuilder::new_with_web_context(context).with_ipc_handler(move |request| {
            // A script run by the app answers here, as an object with the number of its command and its value.
            if let Ok(answer) = serde_json::from_str::<serde_json::Value>(request.body()) {
                if let Some(number) = answer.get("i").and_then(|v| v.as_u64()) {
                    send(json!({ "id": number, "value": answer.get("v").cloned().unwrap_or(serde_json::Value::Null) }));
                }
            }
        });
        builder = os::configure(builder, setup, loading.clone());
        builder = builder.with_url(url.unwrap_or("about:blank"));
        let webview = os::build(builder, &window).map_err(|e| e.to_string())?;
        let page = Page {
            window,
            webview,
            loading,
            markup: Rc::new(RefCell::new(None)),
            first: RefCell::new(os::First::default()),
            shown,
        };
        os::attach(&page)?;
        Ok(page)
    }

    // Opens an address, or shows markup as if it came from it, and answers the command once the page finished.
    pub fn load(&self, id: u64, url: &str, html: Option<String>) {
        *self.loading.borrow_mut() = Some(id);
        if let Err(error) = os::load(self, url, html) {
            self.loading.borrow_mut().take();
            send(json!({ "id": id, "error": error }));
        }
    }

    // Sets the script that runs in every new document before the page's own, in place of the one before.
    pub fn run_first(&self, id: u64, script: &str) {
        os::run_first(self, id, script);
    }

    // Runs a script and answers with what it gives, as text. A promise is waited for, and a script that throws answers null.
    pub fn eval(&self, id: u64, script: &str) {
        let wrapped = format!(
            "(function () {{\n\
             var send = function (v) {{ window.ipc.postMessage(JSON.stringify({{ i: {id}, v: v }})); }};\n\
             try {{\n\
               var value = (function () {{\n\
                 return {}\n\
               }})();\n\
               Promise.resolve(value).then(function (v) {{ send(v === undefined || v === null ? null : String(v)); }}, function () {{ send(null); }});\n\
             }} catch (e) {{ send(null); }}\n\
             }})();",
            script.trim()
        );
        if let Err(error) = self.webview.evaluate_script(&wrapped) {
            send(json!({ "id": id, "error": error.to_string() }));
        }
    }
}

// Two addresses are the same page when they differ only by a fragment or a last slash.
pub fn same_address(a: &str, b: &str) -> bool {
    fn plain(s: &str) -> &str {
        s.split('#').next().unwrap_or(s).trim_end_matches('/')
    }
    plain(a) == plain(b)
}

// The script that keeps pages from writing to the clipboard by themselves.
pub const CLIPBOARD_GUARD: &str = include_str!("guard.js");
