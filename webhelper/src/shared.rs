// What the Mac and Linux pages share: the proxy, the guards wry gives on every system, and the end of a load.
use crate::page::CLIPBOARD_GUARD;
use crate::send;
use serde_json::json;
use std::cell::RefCell;
use std::rc::Rc;
use wry::{NewWindowResponse, PageLoadEvent, ProxyConfig, ProxyEndpoint, WebViewBuilder};

// The proxy every page of the profile goes through.
pub struct Setup {
    pub proxy: Option<ProxyConfig>,
}

// Reads a proxy given as socks5://host:port or http://host:port.
pub fn setup(proxy: Option<&str>) -> Setup {
    let proxy = proxy.and_then(|address| {
        let (scheme, rest) = address.split_once("://").unwrap_or(("http", address));
        let (host, port) = rest.trim_end_matches('/').rsplit_once(':')?;
        let endpoint = ProxyEndpoint { host: host.to_string(), port: port.to_string() };
        Some(if scheme.starts_with("socks") { ProxyConfig::Socks5(endpoint) } else { ProxyConfig::Http(endpoint) })
    });
    Setup { proxy }
}

// Only web addresses open inside a page. Other apps never start from a link.
fn allowed(url: &str) -> bool {
    let url = url.to_ascii_lowercase();
    ["http:", "https:", "about:", "data:", "blob:"].iter().any(|s| url.starts_with(s))
}

// Keeps a page inside its window, and answers the command that loads it once it finished.
pub fn configure<'a>(builder: WebViewBuilder<'a>, loading: Rc<RefCell<Option<u64>>>) -> WebViewBuilder<'a> {
    builder
        .with_initialization_script_for_main_only(CLIPBOARD_GUARD, false)
        .with_new_window_req_handler(|_, _| NewWindowResponse::Deny)
        .with_download_started_handler(|_, _| false)
        .with_navigation_handler(|url| allowed(&url))
        .with_on_page_load_handler(move |event, url| {
            if let PageLoadEvent::Finished = event {
                if let Some(id) = loading.borrow_mut().take() {
                    send(json!({ "id": id, "ok": true, "status": 0, "web": 0, "url": url }));
                }
            }
        })
}
