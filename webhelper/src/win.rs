// The Windows parts of a page, in the WebView2 the system already has.
use crate::page::{same_address, Page, CLIPBOARD_GUARD};
use crate::send;
use serde_json::json;
use std::cell::RefCell;
use std::rc::Rc;
use tao::platform::windows::WindowBuilderExtWindows;
use tao::window::{Window, WindowBuilder};
use webview2_com::Microsoft::Web::WebView2::Win32::*;
use webview2_com::*;
use windows::core::{Interface, BOOL, HSTRING, PWSTR};
use windows::Win32::UI::Shell::SHCreateMemStream;
use wry::{MemoryUsageLevel, WebView, WebViewBuilder, WebViewBuilderExtWindows, WebViewExtWindows};

// The switches every page of the profile starts with.
pub struct Setup {
    switches: String,
}

// The parts of Edge a hidden page never needs are left off, which keeps the memory low. The first three are the ones wry turns off itself.
pub fn setup(proxy: Option<&str>) -> Setup {
    let mut all = String::from(
        "--disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection --disable-gpu --disable-gpu-compositing --renderer-process-limit=2",
    );
    if let Some(address) = proxy {
        all.push_str(" --proxy-server=");
        all.push_str(address);
    }
    Setup { switches: all }
}

// The name WebView2 gave the script that runs first, filled in once it answers.
pub type First = Rc<RefCell<Option<String>>>;

pub fn window(builder: WindowBuilder, shown: bool) -> WindowBuilder {
    builder.with_skip_taskbar(!shown)
}

pub fn configure<'a>(builder: WebViewBuilder<'a>, setup: &Setup, _loading: Rc<RefCell<Option<u64>>>) -> WebViewBuilder<'a> {
    builder.with_additional_browser_args(&setup.switches)
}

pub fn build(builder: WebViewBuilder, window: &Window) -> wry::Result<WebView> {
    builder.build(window)
}

pub fn attach(page: &Page) -> std::result::Result<(), String> {
    if !page.shown {
        // A page nobody sees gives back the memory it can.
        let _ = page.webview.set_memory_usage_level(MemoryUsageLevel::Low);
    }
    hook(page).map_err(|e| e.to_string())
}

pub fn load(page: &Page, url: &str, html: Option<String>) -> std::result::Result<(), String> {
    *page.markup.borrow_mut() = html.map(|h| (url.to_string(), h));
    page.webview.load_url(url).map_err(|e| e.to_string())
}

pub fn run_first(page: &Page, id: u64, script: &str) {
    let core = page.webview.webview();
    let first = page.first.borrow().clone();
    let result = unsafe {
        if let Some(old) = first.borrow_mut().take() {
            let _ = core.RemoveScriptToExecuteOnDocumentCreated(&HSTRING::from(old));
        }
        core.AddScriptToExecuteOnDocumentCreated(
            &HSTRING::from(script),
            &AddScriptToExecuteOnDocumentCreatedCompletedHandler::create(Box::new(move |_, added| {
                *first.borrow_mut() = Some(added);
                send(json!({ "id": id }));
                Ok(())
            })),
        )
    };
    if let Err(error) = result {
        send(json!({ "id": id, "error": error.to_string() }));
    }
}

fn hook(page: &Page) -> windows::core::Result<()> {
    let core = page.webview.webview();
    let environment = page.webview.environment();
    let loading = page.loading.clone();
    let mut token = 0;
    unsafe {
        guard(&core)?;
        core.add_NavigationCompleted(
            &NavigationCompletedEventHandler::create(Box::new(move |sender, args| {
                let Some(args) = args else { return Ok(()) };
                if loading.borrow().is_none() {
                    return Ok(());
                }
                let mut ok = BOOL::default();
                args.IsSuccess(&mut ok)?;
                let mut web = COREWEBVIEW2_WEB_ERROR_STATUS::default();
                args.WebErrorStatus(&mut web)?;
                let mut status = 0;
                if let Ok(second) = args.cast::<ICoreWebView2NavigationCompletedEventArgs2>() {
                    let _ = second.HttpStatusCode(&mut status);
                }
                // A navigation that another one replaced, such as a redirect, is not the end of the load.
                if !ok.as_bool() && status == 0 && web == COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED {
                    return Ok(());
                }
                let Some(id) = loading.borrow_mut().take() else { return Ok(()) };
                let mut address = PWSTR::null();
                let url = match sender {
                    Some(view) if view.Source(&mut address).is_ok() => take_pwstr(address),
                    _ => String::new(),
                };
                send(json!({ "id": id, "ok": ok.as_bool(), "status": status, "web": web.0, "url": url }));
                Ok(())
            })),
            &mut token,
        )?;
        core.AddWebResourceRequestedFilter(&HSTRING::from("*"), COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT)?;
        let markup = page.markup.clone();
        core.add_WebResourceRequested(
            &WebResourceRequestedEventHandler::create(Box::new(move |_, args| {
                let Some(args) = args else { return Ok(()) };
                if markup.borrow().is_none() {
                    return Ok(());
                }
                let mut uri = PWSTR::null();
                args.Request()?.Uri(&mut uri)?;
                let uri = take_pwstr(uri);
                let html = match markup.borrow().as_ref() {
                    Some((address, html)) if same_address(address, &uri) => html.clone(),
                    _ => return Ok(()),
                };
                markup.borrow_mut().take();
                let stream = SHCreateMemStream(Some(html.as_bytes()));
                let response = environment.CreateWebResourceResponse(
                    stream.as_ref(),
                    200,
                    &HSTRING::from("OK"),
                    &HSTRING::from("Content-Type: text/html; charset=utf-8"),
                )?;
                args.SetResponse(&response)?;
                Ok(())
            })),
            &mut token,
        )?;
    }
    Ok(())
}

// Keeps a page inside its window: no popup windows, no downloads, no permissions, no other apps opened by a link, no alert windows, and no clipboard writes by the page. An ad on a source page opened a window with a fake bot check before.
unsafe fn guard(core: &ICoreWebView2) -> windows::core::Result<()> {
    let mut token = 0;
    core.add_NewWindowRequested(
        &NewWindowRequestedEventHandler::create(Box::new(|_, args| {
            if let Some(args) = args {
                args.SetHandled(true)?;
            }
            Ok(())
        })),
        &mut token,
    )?;
    core.add_PermissionRequested(
        &PermissionRequestedEventHandler::create(Box::new(|_, args| {
            if let Some(args) = args {
                args.SetState(COREWEBVIEW2_PERMISSION_STATE_DENY)?;
            }
            Ok(())
        })),
        &mut token,
    )?;
    if let Ok(fourth) = core.cast::<ICoreWebView2_4>() {
        fourth.add_DownloadStarting(
            &DownloadStartingEventHandler::create(Box::new(|_, args| {
                if let Some(args) = args {
                    args.SetCancel(true)?;
                    args.SetHandled(true)?;
                }
                Ok(())
            })),
            &mut token,
        )?;
    }
    if let Ok(eighteenth) = core.cast::<ICoreWebView2_18>() {
        eighteenth.add_LaunchingExternalUriScheme(
            &LaunchingExternalUriSchemeEventHandler::create(Box::new(|_, args| {
                if let Some(args) = args {
                    args.SetCancel(true)?;
                }
                Ok(())
            })),
            &mut token,
        )?;
    }
    core.Settings()?.SetAreDefaultScriptDialogsEnabled(false)?;
    core.AddScriptToExecuteOnDocumentCreated(
        &HSTRING::from(CLIPBOARD_GUARD),
        &AddScriptToExecuteOnDocumentCreatedCompletedHandler::create(Box::new(|_, _| Ok(()))),
    )?;
    Ok(())
}
