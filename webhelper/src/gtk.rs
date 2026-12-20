// The Linux parts of a page, in WebKitGTK.
use crate::page::Page;
use crate::send;
use serde_json::json;
use std::cell::RefCell;
use std::rc::Rc;
use tao::platform::unix::{WindowBuilderExtUnix, WindowExtUnix};
use tao::window::{Window, WindowBuilder};
use webkit2gtk::{UserContentInjectedFrames, UserContentManagerExt, UserScript, UserScriptInjectionTime, WebViewExt};
use wry::{WebView, WebViewBuilder, WebViewBuilderExtUnix, WebViewExtUnix};

pub use crate::shared::{setup, Setup};

// The script that runs first, kept so it can be taken out again.
pub type First = Option<UserScript>;

pub fn window(builder: WindowBuilder, shown: bool) -> WindowBuilder {
    builder.with_skip_taskbar(!shown)
}

pub fn configure<'a>(builder: WebViewBuilder<'a>, setup: &Setup, loading: Rc<RefCell<Option<u64>>>) -> WebViewBuilder<'a> {
    let builder = match &setup.proxy {
        Some(proxy) => builder.with_proxy_config(proxy.clone()),
        None => builder,
    };
    crate::shared::configure(builder, loading)
}

// The web view goes in the box of the window, which works on X11 and Wayland alike.
pub fn build(builder: WebViewBuilder, window: &Window) -> wry::Result<WebView> {
    match window.default_vbox() {
        Some(vbox) => builder.build_gtk(vbox),
        None => builder.build(window),
    }
}

pub fn attach(_page: &Page) -> Result<(), String> {
    Ok(())
}

// Markup is shown with the address as its base, so it runs as that site with its cookies.
pub fn load(page: &Page, url: &str, html: Option<String>) -> Result<(), String> {
    match html {
        Some(markup) => {
            page.webview.webview().load_html(&markup, Some(url));
            Ok(())
        }
        None => page.webview.load_url(url).map_err(|e| e.to_string()),
    }
}

pub fn run_first(page: &Page, id: u64, script: &str) {
    let Some(manager) = page.webview.webview().user_content_manager() else {
        send(json!({ "id": id, "error": "no script manager" }));
        return;
    };
    let mut first = page.first.borrow_mut();
    if let Some(old) = first.take() {
        manager.remove_script(&old);
    }
    let added = UserScript::new(script, UserContentInjectedFrames::AllFrames, UserScriptInjectionTime::Start, &[], &[]);
    manager.add_script(&added);
    *first = Some(added);
    send(json!({ "id": id }));
}
