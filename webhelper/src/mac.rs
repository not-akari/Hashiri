// The Mac parts of a page, in the WebKit the system already has.
use crate::page::Page;
use crate::send;
use objc2::rc::Retained;
use objc2::{MainThreadMarker, MainThreadOnly};
use objc2_foundation::{NSArray, NSString, NSURL};
use objc2_web_kit::{WKUserScript, WKUserScriptInjectionTime};
use serde_json::json;
use std::cell::RefCell;
use std::rc::Rc;
use tao::window::{Window, WindowBuilder};
use wry::{WebView, WebViewBuilder, WebViewExtMacOS};

pub use crate::shared::{setup, Setup};

// The scripts wry added before any of the app's, kept so the script that runs first can be swapped.
#[derive(Default)]
pub struct First {
    base: Option<Retained<NSArray<WKUserScript>>>,
}

// A Mac app with no Dock icon hides its windows from the Dock already.
pub fn window(builder: WindowBuilder, _shown: bool) -> WindowBuilder {
    builder
}

pub fn configure<'a>(builder: WebViewBuilder<'a>, setup: &Setup, loading: Rc<RefCell<Option<u64>>>) -> WebViewBuilder<'a> {
    // A proxy needs macOS 14, which wry only allows with a feature this helper leaves off, so pages go direct.
    let _ = &setup.proxy;
    crate::shared::configure(builder, loading)
}

pub fn build(builder: WebViewBuilder, window: &Window) -> wry::Result<WebView> {
    builder.build(window)
}

pub fn attach(page: &Page) -> Result<(), String> {
    let scripts = unsafe { page.webview.manager().userScripts() };
    page.first.borrow_mut().base = Some(scripts);
    Ok(())
}

// Markup is shown with the address as its base, so it runs as that site with its cookies.
pub fn load(page: &Page, url: &str, html: Option<String>) -> Result<(), String> {
    match html {
        Some(markup) => {
            let base = NSURL::URLWithString(&NSString::from_str(url));
            unsafe { page.webview.webview().loadHTMLString_baseURL(&NSString::from_str(&markup), base.as_deref()) };
            Ok(())
        }
        None => page.webview.load_url(url).map_err(|e| e.to_string()),
    }
}

pub fn run_first(page: &Page, id: u64, script: &str) {
    let Some(mtm) = MainThreadMarker::new() else {
        send(json!({ "id": id, "error": "not on the main thread" }));
        return;
    };
    let manager = page.webview.manager();
    let first = page.first.borrow();
    unsafe {
        manager.removeAllUserScripts();
        if let Some(base) = &first.base {
            for kept in base.iter() {
                manager.addUserScript(&kept);
            }
        }
        let added = WKUserScript::initWithSource_injectionTime_forMainFrameOnly(
            WKUserScript::alloc(mtm),
            &NSString::from_str(script),
            WKUserScriptInjectionTime::AtDocumentStart,
            false,
        );
        manager.addUserScript(&added);
    }
    send(json!({ "id": id }));
}
