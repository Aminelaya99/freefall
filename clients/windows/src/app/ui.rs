//! The window, the tray icon and the runs (Windows only).
//!
//! One plain Win32 window built with the `windows` crate the client already
//! uses (no new dependency): a request box with Run, Talk and Stop, the mode
//! and the app to act on, the model and its key, the speech language, and
//! the run's output. Closing the window keeps Freefall in the tray;
//! Ctrl+Alt+Space opens it and starts listening from anywhere.
//!
//! A run is `freefall-windows.exe` from the same folder, started with the
//! arguments and environment from [`super::client_args`] and
//! [`super::client_env`], with no console window. Its stdout and stderr
//! stream into the output box. Stop ends that process; the brain it started
//! exits with it (FREEFALL_EXIT_WITH_APP).

use std::cell::{Cell, RefCell};
use std::collections::VecDeque;
use std::io::{BufRead, BufReader};
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use windows::Win32::Foundation::{HINSTANCE, HWND, LPARAM, LRESULT, POINT, RECT, WPARAM};
use windows::Win32::Graphics::Gdi::{
    CreateFontW, DEFAULT_CHARSET, DeleteObject, FW_NORMAL, FW_SEMIBOLD, GetStockObject, HBRUSH, HFONT, HGDIOBJ,
    WHITE_BRUSH,
};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::Controls::{
    BST_CHECKED, BST_UNCHECKED, EM_REPLACESEL, EM_SETCUEBANNER, EM_SETLIMITTEXT, EM_SETSEL,
};
use windows::Win32::UI::HiDpi::GetDpiForSystem;
use windows::Win32::UI::Input::KeyboardAndMouse::{
    EnableWindow, MOD_ALT, MOD_CONTROL, MOD_NOREPEAT, RegisterHotKey, SetFocus, UnregisterHotKey, VK_SPACE,
};
use windows::Win32::UI::Shell::{
    NIF_ICON, NIF_INFO, NIF_MESSAGE, NIF_TIP, NIIF_INFO, NIM_ADD, NIM_DELETE, NIM_MODIFY, NOTIFYICONDATAW,
    Shell_NotifyIconW,
};
use windows::Win32::UI::WindowsAndMessaging::*;
use windows::core::{HSTRING, PCWSTR, w};

use super::{
    AppMode, PROVIDERS, Settings, check_run, client_args, client_env, consent_text, creds, finished, shown, speech,
};

const WM_APP_LINES: u32 = WM_APP + 1;
const WM_APP_DONE: u32 = WM_APP + 2;
const WM_APP_SPEECH: u32 = WM_APP + 3;
const WM_APP_TRAY: u32 = WM_APP + 4;

const ID_RUN: i32 = 101;
const ID_TALK: i32 = 102;
const ID_STOP: i32 = 103;
const ID_MODE: i32 = 104;
const ID_PROVIDER: i32 = 105;
const ID_SAVEKEY: i32 = 106;
const ID_LANG: i32 = 107;
const ID_AUTORUN: i32 = 108;
const ID_CLEAR: i32 = 109;
const ID_MENU_SHOW: usize = 201;
const ID_MENU_TALK: usize = 202;
const ID_MENU_EXIT: usize = 203;
const HOTKEY_TALK: i32 = 1;
/// Characters kept in the output box (the oldest go first).
const OUTPUT_LIMIT: usize = 60_000;

#[derive(Clone, Copy, Default)]
struct Ctl {
    main: HWND,
    request: HWND,
    run: HWND,
    talk: HWND,
    stop: HWND,
    status: HWND,
    mode: HWND,
    app: HWND,
    provider: HWND,
    model: HWND,
    key: HWND,
    hint: HWND,
    lang: HWND,
    autorun: HWND,
    output: HWND,
    labels: [HWND; 8],
    clear: HWND,
    savekey: HWND,
}

struct State {
    settings: Settings,
    settings_path: Option<PathBuf>,
    exe_dir: PathBuf,
    child: Arc<Mutex<Option<Child>>>,
    running: bool,
    listening: bool,
    languages: Vec<(String, String)>,
    lines: Arc<Mutex<VecDeque<String>>>,
    done: Arc<Mutex<Option<Option<i32>>>>,
    heard: Arc<Mutex<Option<Result<String, String>>>>,
    tray_tip_shown: bool,
    font: HFONT,
    bold: HFONT,
    scale: f32,
}

thread_local! {
    static CTL: Cell<Ctl> = Cell::new(Ctl::default());
    static ST: RefCell<Option<State>> = const { RefCell::new(None) };
}

fn ctl() -> Ctl {
    CTL.with(Cell::get)
}

fn with<R>(f: impl FnOnce(&mut State) -> R) -> Option<R> {
    ST.with(|s| s.try_borrow_mut().ok().and_then(|mut s| s.as_mut().map(f)))
}

/// A window handle that may cross threads to post a message back.
#[derive(Clone, Copy)]
struct Post(isize);
unsafe impl Send for Post {}
impl Post {
    fn post(self, msg: u32, w: usize) {
        // SAFETY: PostMessageW is thread-safe; a closed window just drops it.
        unsafe {
            let _ = PostMessageW(Some(HWND(self.0 as *mut _)), msg, WPARAM(w), LPARAM(0));
        }
    }
}

pub fn main() -> i32 {
    // SAFETY: process-wide setup before any window; then a plain message loop.
    unsafe {
        let _ = SetProcessDpiAwarenessContextSafe();
        let instance: HINSTANCE = GetModuleHandleW(None).map(Into::into).unwrap_or_default();
        // One Freefall window: a second launch shows the first.
        if let Ok(existing) = FindWindowW(w!("FreefallAppWindow"), PCWSTR::null()) {
            if !existing.is_invalid() {
                let _ = ShowWindow(existing, SW_SHOW);
                let _ = ShowWindow(existing, SW_RESTORE);
                let _ = SetForegroundWindow(existing);
                return 0;
            }
        }
        let icon = app_icon();
        let class = WNDCLASSEXW {
            cbSize: size_of::<WNDCLASSEXW>() as u32,
            lpfnWndProc: Some(wndproc),
            hInstance: instance,
            hIcon: icon,
            hIconSm: icon,
            hCursor: LoadCursorW(None, IDC_ARROW).unwrap_or_default(),
            hbrBackground: HBRUSH(GetStockObject(WHITE_BRUSH).0),
            lpszClassName: w!("FreefallAppWindow"),
            ..Default::default()
        };
        if RegisterClassExW(&class) == 0 {
            return 1;
        }
        let scale = GetDpiForSystem() as f32 / 96.0;
        let s = |v: i32| (v as f32 * scale) as i32;
        let Ok(main) = CreateWindowExW(
            WINDOW_EX_STYLE::default(),
            w!("FreefallAppWindow"),
            w!("Freefall"),
            WS_OVERLAPPEDWINDOW,
            CW_USEDEFAULT,
            CW_USEDEFAULT,
            s(620),
            s(720),
            None,
            None,
            Some(instance),
            None,
        ) else {
            return 1;
        };
        build(main, instance, scale);
        add_tray(main, icon);
        let _ = RegisterHotKey(
            Some(main),
            HOTKEY_TALK,
            MOD_CONTROL | MOD_ALT | MOD_NOREPEAT,
            VK_SPACE.0 as u32,
        );
        let _ = ShowWindow(main, SW_SHOW);
        let _ = SetFocus(Some(ctl().request));
        let mut msg = MSG::default();
        while GetMessageW(&mut msg, None, 0, 0).0 > 0 {
            // Tab between controls, Enter on the default button.
            if IsDialogMessageW(main, &msg).as_bool() {
                continue;
            }
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        msg.wParam.0 as i32
    }
}

#[allow(non_snake_case)]
unsafe fn SetProcessDpiAwarenessContextSafe() -> windows::core::Result<()> {
    use windows::Win32::UI::HiDpi::{DPI_AWARENESS_CONTEXT_SYSTEM_AWARE, SetProcessDpiAwarenessContext};
    unsafe { SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_SYSTEM_AWARE) }
}

/// `freefall.ico` next to the install's `bin\`, else Windows' app icon.
unsafe fn app_icon() -> HICON {
    let exe = std::env::current_exe().unwrap_or_default();
    let candidates = [
        exe.with_file_name("freefall.ico"),
        exe.parent()
            .and_then(|p| p.parent())
            .map(|p| p.join("freefall.ico"))
            .unwrap_or_default(),
    ];
    for path in candidates {
        if path.is_file() {
            let h = unsafe {
                LoadImageW(
                    None,
                    &HSTRING::from(path.as_os_str()),
                    IMAGE_ICON,
                    0,
                    0,
                    LR_LOADFROMFILE | LR_DEFAULTSIZE,
                )
            };
            if let Ok(h) = h {
                return HICON(h.0);
            }
        }
    }
    unsafe { LoadIconW(None, IDI_APPLICATION).unwrap_or_default() }
}

unsafe fn child(
    parent: HWND,
    instance: HINSTANCE,
    class: PCWSTR,
    text: &str,
    style: u32,
    id: i32,
    font: HFONT,
) -> HWND {
    let h = unsafe {
        CreateWindowExW(
            WINDOW_EX_STYLE::default(),
            class,
            &HSTRING::from(text),
            WINDOW_STYLE(WS_CHILD.0 | WS_VISIBLE.0 | style),
            0,
            0,
            10,
            10,
            Some(parent),
            Some(HMENU(id as isize as *mut _)),
            Some(instance),
            None,
        )
        .unwrap_or_default()
    };
    unsafe { SendMessageW(h, WM_SETFONT, Some(WPARAM(font.0 as usize)), Some(LPARAM(1))) };
    h
}

unsafe fn build(main: HWND, instance: HINSTANCE, scale: f32) {
    let px = |pt: i32| -((pt as f32 * scale * 96.0 / 72.0) as i32);
    let font = unsafe {
        CreateFontW(
            px(10),
            0,
            0,
            0,
            FW_NORMAL.0 as i32,
            0,
            0,
            0,
            DEFAULT_CHARSET,
            Default::default(),
            Default::default(),
            Default::default(),
            0,
            w!("Segoe UI"),
        )
    };
    let bold = unsafe {
        CreateFontW(
            px(10),
            0,
            0,
            0,
            FW_SEMIBOLD.0 as i32,
            0,
            0,
            0,
            DEFAULT_CHARSET,
            Default::default(),
            Default::default(),
            Default::default(),
            0,
            w!("Segoe UI"),
        )
    };
    let exe = std::env::current_exe().unwrap_or_default();
    let exe_dir = exe.parent().map(PathBuf::from).unwrap_or_default();
    let settings_path = super::settings_path(std::env::var_os("APPDATA").map(PathBuf::from));
    let settings = settings_path.as_deref().map(Settings::load).unwrap_or_default();
    let languages = speech::languages();

    let ss = |s: i32| s as u32;
    let edit = w!("EDIT");
    let button = w!("BUTTON");
    let combo = w!("COMBOBOX");
    let stat = w!("STATIC");
    let tab = WS_TABSTOP.0;
    let mut c = Ctl { main, ..Ctl::default() };
    unsafe {
        c.labels[0] = child(main, instance, stat, "What should Freefall do?", 0, 0, bold);
        c.request = child(
            main,
            instance,
            edit,
            "",
            tab | WS_BORDER.0 | ss(ES_MULTILINE) | ss(ES_AUTOVSCROLL) | ss(ES_WANTRETURN) | WS_VSCROLL.0,
            0,
            font,
        );
        c.run = child(main, instance, button, "Run", tab | ss(BS_DEFPUSHBUTTON), ID_RUN, bold);
        c.talk = child(main, instance, button, "Talk (Ctrl+Alt+Space)", tab, ID_TALK, font);
        c.stop = child(main, instance, button, "Stop", tab, ID_STOP, font);
        c.status = child(main, instance, stat, "Ready.", SS_ENDELLIPSIS_BITS, 0, font);

        c.labels[1] = child(main, instance, stat, "Mode", 0, 0, bold);
        c.mode = child(
            main,
            instance,
            combo,
            "",
            tab | ss(CBS_DROPDOWNLIST) | WS_VSCROLL.0,
            ID_MODE,
            font,
        );
        c.labels[2] = child(main, instance, stat, "App to act on", 0, 0, font);
        c.app = child(
            main,
            instance,
            edit,
            &settings.target_app,
            tab | WS_BORDER.0 | ss(ES_AUTOHSCROLL),
            0,
            font,
        );

        c.labels[3] = child(main, instance, stat, "Model", 0, 0, bold);
        c.provider = child(
            main,
            instance,
            combo,
            "",
            tab | ss(CBS_DROPDOWNLIST) | WS_VSCROLL.0,
            ID_PROVIDER,
            font,
        );
        c.model = child(
            main,
            instance,
            edit,
            &settings.model,
            tab | WS_BORDER.0 | ss(ES_AUTOHSCROLL),
            0,
            font,
        );
        c.labels[4] = child(main, instance, stat, "API key", 0, 0, font);
        c.key = child(
            main,
            instance,
            edit,
            "",
            tab | WS_BORDER.0 | ss(ES_AUTOHSCROLL) | ss(ES_PASSWORD),
            0,
            font,
        );
        c.savekey = child(main, instance, button, "Save key", tab, ID_SAVEKEY, font);
        c.hint = child(main, instance, stat, "", SS_ENDELLIPSIS_BITS, 0, font);

        c.labels[5] = child(main, instance, stat, "Voice", 0, 0, bold);
        c.lang = child(
            main,
            instance,
            combo,
            "",
            tab | ss(CBS_DROPDOWNLIST) | WS_VSCROLL.0,
            ID_LANG,
            font,
        );
        c.autorun = child(
            main,
            instance,
            button,
            "Run as soon as I stop talking",
            tab | ss(BS_AUTOCHECKBOX),
            ID_AUTORUN,
            font,
        );

        c.labels[6] = child(main, instance, stat, "Output", 0, 0, bold);
        c.clear = child(main, instance, button, "Clear", tab, ID_CLEAR, font);
        c.output = child(
            main,
            instance,
            edit,
            "",
            WS_BORDER.0 | ss(ES_MULTILINE) | ss(ES_AUTOVSCROLL) | ss(ES_READONLY) | WS_VSCROLL.0,
            0,
            font,
        );
        c.labels[7] = child(main, instance, stat, "Esc twice stops everything.", 0, 0, font);

        for m in AppMode::ALL {
            SendMessageW(
                c.mode,
                CB_ADDSTRING,
                None,
                Some(LPARAM(HSTRING::from(m.label()).as_ptr() as isize)),
            );
        }
        SendMessageW(c.mode, CB_SETCURSEL, Some(WPARAM(settings.mode.index())), None);
        for p in PROVIDERS {
            SendMessageW(
                c.provider,
                CB_ADDSTRING,
                None,
                Some(LPARAM(HSTRING::from(p.name).as_ptr() as isize)),
            );
        }
        let pi = PROVIDERS
            .iter()
            .position(|p| p.name == settings.provider().name)
            .unwrap_or(0);
        SendMessageW(c.provider, CB_SETCURSEL, Some(WPARAM(pi)), None);
        SendMessageW(
            c.lang,
            CB_ADDSTRING,
            None,
            Some(LPARAM(w!("Windows speech language").as_ptr() as isize)),
        );
        let mut li = 0;
        for (i, (tag, name)) in languages.iter().enumerate() {
            SendMessageW(
                c.lang,
                CB_ADDSTRING,
                None,
                Some(LPARAM(HSTRING::from(format!("{name} ({tag})")).as_ptr() as isize)),
            );
            if tag.eq_ignore_ascii_case(&settings.speech_language) {
                li = i + 1;
            }
        }
        SendMessageW(c.lang, CB_SETCURSEL, Some(WPARAM(li)), None);
        let check = if settings.run_after_speech {
            BST_CHECKED
        } else {
            BST_UNCHECKED
        };
        SendMessageW(c.autorun, BM_SETCHECK, Some(WPARAM(check.0 as usize)), None);
        SendMessageW(
            c.request,
            EM_SETCUEBANNER,
            Some(WPARAM(1)),
            Some(LPARAM(
                w!("e.g. open Notepad and write a shopping list").as_ptr() as isize
            )),
        );
        SendMessageW(
            c.app,
            EM_SETCUEBANNER,
            Some(WPARAM(1)),
            Some(LPARAM(
                w!("empty = full screen; or notepad, chrome...").as_ptr() as isize
            )),
        );
        SendMessageW(c.output, EM_SETLIMITTEXT, Some(WPARAM(0)), None);
    }
    CTL.with(|cell| cell.set(c));
    ST.with(|s| {
        *s.borrow_mut() = Some(State {
            settings,
            settings_path,
            exe_dir,
            child: Arc::new(Mutex::new(None)),
            running: false,
            listening: false,
            languages,
            lines: Arc::new(Mutex::new(VecDeque::new())),
            done: Arc::new(Mutex::new(None)),
            heard: Arc::new(Mutex::new(None)),
            tray_tip_shown: false,
            font,
            bold,
            scale,
        })
    });
    provider_changed();
    refresh_buttons();
    layout();
}

/// Places every control for the window's current size.
fn layout() {
    let c = ctl();
    let scale = with(|s| s.scale).unwrap_or(1.0);
    let s = |v: i32| (v as f32 * scale) as i32;
    let mut r = RECT::default();
    // SAFETY: plain window calls on our own controls.
    unsafe {
        let _ = GetClientRect(c.main, &mut r);
        let w = r.right - s(24);
        let x = s(12);
        let mut y = s(10);
        let place = |h: HWND, x: i32, y: i32, w: i32, hh: i32| {
            let _ = MoveWindow(h, x, y, w, hh, true);
        };
        let line = s(24);
        place(c.labels[0], x, y, w, s(20));
        y += s(22);
        place(c.request, x, y, w, s(64));
        y += s(70);
        let bw = s(90);
        place(c.run, x, y, bw, s(30));
        place(c.talk, x + bw + s(8), y, s(170), s(30));
        place(c.stop, x + bw + s(186), y, s(70), s(30));
        place(c.status, x + bw + s(264), y + s(6), w - bw - s(264), s(20));
        y += s(42);

        let half = (w - s(12)) / 2;
        place(c.labels[1], x, y, half, s(20));
        place(c.labels[2], x + half + s(12), y, half, s(20));
        y += s(22);
        place(c.mode, x, y, half, s(200));
        place(c.app, x + half + s(12), y, half, line);
        y += s(36);

        place(c.labels[3], x, y, w, s(20));
        y += s(22);
        place(c.provider, x, y, half, s(240));
        place(c.model, x + half + s(12), y, half, line);
        y += s(32);
        place(c.labels[4], x, y + s(3), s(60), s(20));
        place(c.key, x + s(64), y, w - s(64) - s(100), line);
        place(c.savekey, x + w - s(92), y - s(1), s(92), s(26));
        y += s(28);
        place(c.hint, x, y, w, s(20));
        y += s(28);

        place(c.labels[5], x, y, w, s(20));
        y += s(22);
        place(c.lang, x, y, half, s(300));
        place(c.autorun, x + half + s(12), y, half, line);
        y += s(36);

        place(c.labels[6], x, y + s(4), s(80), s(20));
        place(c.clear, x + w - s(70), y, s(70), s(24));
        y += s(28);
        let foot = s(22);
        place(c.output, x, y, w, (r.bottom - y - foot - s(10)).max(s(60)));
        place(c.labels[7], x, r.bottom - foot - s(4), w, s(20));
    }
}

fn text_of(h: HWND) -> String {
    // SAFETY: reads our own control's text into a buffer of its length.
    unsafe {
        let n = GetWindowTextLengthW(h);
        let mut buf = vec![0u16; n as usize + 1];
        let got = GetWindowTextW(h, &mut buf);
        String::from_utf16_lossy(&buf[..got as usize])
    }
}

fn set_text(h: HWND, t: &str) {
    // SAFETY: sets our own control's text.
    unsafe {
        let _ = SetWindowTextW(h, &HSTRING::from(t));
    }
}

fn selected(h: HWND) -> usize {
    // SAFETY: reads a combo box selection.
    let i = unsafe { SendMessageW(h, CB_GETCURSEL, None, None).0 };
    i.max(0) as usize
}

fn status(t: &str) {
    set_text(ctl().status, t);
}

/// Appends lines to the output box, keeping it under [`OUTPUT_LIMIT`].
fn append(lines: &[String]) {
    if lines.is_empty() {
        return;
    }
    let out = ctl().output;
    let mut add = String::new();
    for l in lines {
        add.push_str(l);
        add.push_str("\r\n");
    }
    // SAFETY: edit-control messages on our own read-only box.
    unsafe {
        let len = GetWindowTextLengthW(out) as usize;
        if len + add.len() > OUTPUT_LIMIT {
            SendMessageW(out, EM_SETSEL, Some(WPARAM(0)), Some(LPARAM((len / 2) as isize)));
            SendMessageW(
                out,
                EM_REPLACESEL,
                Some(WPARAM(0)),
                Some(LPARAM(w!("").as_ptr() as isize)),
            );
        }
        let len = GetWindowTextLengthW(out) as isize;
        SendMessageW(out, EM_SETSEL, Some(WPARAM(len as usize)), Some(LPARAM(len)));
        SendMessageW(
            out,
            EM_REPLACESEL,
            Some(WPARAM(0)),
            Some(LPARAM(HSTRING::from(add).as_ptr() as isize)),
        );
    }
}

/// Reads the controls into the settings and saves them.
fn sync_settings() {
    let c = ctl();
    let model = text_of(c.model);
    let app = super::clean_app_name(&text_of(c.app));
    let pi = selected(c.provider).min(PROVIDERS.len() - 1);
    let mi = selected(c.mode).min(AppMode::ALL.len() - 1);
    let li = selected(c.lang);
    // SAFETY: reads a checkbox.
    let autorun = unsafe { SendMessageW(c.autorun, BM_GETCHECK, None, None).0 } == BST_CHECKED.0 as isize;
    with(|s| {
        s.settings.provider = PROVIDERS[pi].name.into();
        s.settings.model = model.trim().into();
        s.settings.mode = AppMode::ALL[mi];
        s.settings.target_app = app;
        s.settings.speech_language = if li == 0 {
            String::new()
        } else {
            s.languages.get(li - 1).map(|l| l.0.clone()).unwrap_or_default()
        };
        s.settings.run_after_speech = autorun;
        if let Some(p) = &s.settings_path {
            let _ = s.settings.save(p);
        }
    });
}

fn provider_changed() {
    let c = ctl();
    let p = PROVIDERS[selected(c.provider).min(PROVIDERS.len() - 1)];
    let saved = p.key_env.and_then(creds::load).is_some();
    let cue = format!("model (default {})", p.default_model);
    // SAFETY: control state updates on our own window.
    unsafe {
        SendMessageW(
            c.model,
            EM_SETCUEBANNER,
            Some(WPARAM(1)),
            Some(LPARAM(HSTRING::from(cue).as_ptr() as isize)),
        );
        let _ = EnableWindow(c.key, p.key_env.is_some());
        let _ = EnableWindow(c.savekey, p.key_env.is_some());
        let cue = if saved {
            "saved in Credential Manager (paste to replace)"
        } else {
            "paste your key"
        };
        SendMessageW(
            c.key,
            EM_SETCUEBANNER,
            Some(WPARAM(1)),
            Some(LPARAM(HSTRING::from(cue).as_ptr() as isize)),
        );
    }
    set_text(c.key, "");
    let hint = match (p.key_env, saved) {
        (Some(_), true) => format!("Key saved. {}", p.key_hint),
        (Some(_), false) => format!("No key yet. Get one at {}", p.key_hint),
        (None, _) => p.key_hint.to_string(),
    };
    set_text(c.hint, &hint);
}

fn save_key() {
    let c = ctl();
    let p = PROVIDERS[selected(c.provider).min(PROVIDERS.len() - 1)];
    let Some(env) = p.key_env else { return };
    let key = text_of(c.key);
    match creds::save(env, &key) {
        Ok(()) => {
            status(if key.trim().is_empty() {
                "Key removed."
            } else {
                "Key saved."
            });
        }
        Err(e) => message(&e, MB_ICONERROR),
    }
    provider_changed();
}

fn refresh_buttons() {
    let c = ctl();
    let (running, listening) = with(|s| (s.running, s.listening)).unwrap_or((false, false));
    // SAFETY: enables or disables our own buttons.
    unsafe {
        let _ = EnableWindow(c.run, !running && !listening);
        let _ = EnableWindow(c.talk, !running && !listening);
        let _ = EnableWindow(c.stop, running);
    }
    set_text(
        c.talk,
        if listening {
            "Listening..."
        } else {
            "Talk (Ctrl+Alt+Space)"
        },
    );
}

fn message(text: &str, kind: MESSAGEBOX_STYLE) {
    // SAFETY: a modal message box owned by our window.
    unsafe {
        MessageBoxW(Some(ctl().main), &HSTRING::from(text), w!("Freefall"), kind);
    }
}

fn start_run() {
    sync_settings();
    let request = text_of(ctl().request);
    let Some((settings, exe_dir)) = with(|s| (s.settings.clone(), s.exe_dir.clone())) else {
        return;
    };
    let key = settings.provider().key_env.and_then(creds::load);
    if let Some(why) = check_run(&settings, &request, key.is_some()) {
        status(&why);
        message(&why, MB_ICONINFORMATION);
        return;
    }
    // The app's consent: once per company, before the first frame.
    let company = settings.provider().company.to_string();
    if !settings.accepted.contains(&company) {
        // SAFETY: a modal question owned by our window.
        let answer = unsafe {
            MessageBoxW(
                Some(ctl().main),
                &HSTRING::from(consent_text(&settings)),
                w!("Freefall: before the first run"),
                MB_YESNO | MB_ICONQUESTION,
            )
        };
        if answer != IDYES {
            status("Not started: sharing was not allowed.");
            return;
        }
        with(|s| {
            s.settings.accepted.insert(company.clone());
            if let Some(p) = &s.settings_path {
                let _ = s.settings.save(p);
            }
        });
    }
    let client = exe_dir.join("freefall-windows.exe");
    if !client.is_file() {
        message(
            &format!("{} is missing. Reinstall Freefall.", client.display()),
            MB_ICONERROR,
        );
        return;
    }
    let mut cmd = Command::new(&client);
    cmd.args(client_args(&settings, &request, true))
        .envs(client_env(&settings, key))
        .current_dir(&exe_dir)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        // CREATE_NO_WINDOW: no console flashes up.
        .creation_flags(0x0800_0000);
    let mut proc = match cmd.spawn() {
        Ok(p) => p,
        Err(e) => {
            message(&format!("Freefall could not start: {e}"), MB_ICONERROR);
            return;
        }
    };
    let post = Post(ctl().main.0 as isize);
    let Some((lines, done, slot)) = with(|s| (s.lines.clone(), s.done.clone(), s.child.clone())) else {
        return;
    };
    append(&[
        String::new(),
        format!("> {}  [{} | {}]", request.trim(), settings.spec(), settings.mode.flag()),
    ]);
    for pipe in [
        proc.stdout.take().map(|p| Box::new(p) as Box<dyn std::io::Read + Send>),
        proc.stderr.take().map(|p| Box::new(p) as Box<dyn std::io::Read + Send>),
    ]
    .into_iter()
    .flatten()
    {
        let lines = lines.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(pipe).lines().map_while(Result::ok) {
                if let Some(l) = shown(&line) {
                    lines.lock().unwrap().push_back(l);
                    post.post(WM_APP_LINES, 0);
                }
            }
        });
    }
    *slot.lock().unwrap() = Some(proc);
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(Duration::from_millis(150));
            let mut guard = slot.lock().unwrap();
            let Some(p) = guard.as_mut() else {
                *done.lock().unwrap() = Some(None);
                break;
            };
            match p.try_wait() {
                Ok(Some(status)) => {
                    *guard = None;
                    *done.lock().unwrap() = Some(status.code());
                    break;
                }
                Ok(None) => {}
                Err(_) => {
                    *guard = None;
                    *done.lock().unwrap() = Some(None);
                    break;
                }
            }
        }
        // Let the readers flush the last lines first.
        std::thread::sleep(Duration::from_millis(200));
        post.post(WM_APP_DONE, 0);
    });
    with(|s| s.running = true);
    status("Working... (Esc twice or Stop to stop)");
    refresh_buttons();
}

fn stop_run() {
    if let Some(slot) = with(|s| s.child.clone()) {
        if let Some(p) = slot.lock().unwrap().as_mut() {
            let _ = p.kill();
        }
    }
    status("Stopping...");
}

fn start_listening() {
    sync_settings();
    let Some((busy, language, heard)) = with(|s| {
        (
            s.running || s.listening,
            s.settings.speech_language.clone(),
            s.heard.clone(),
        )
    }) else {
        return;
    };
    if busy {
        return;
    }
    with(|s| s.listening = true);
    refresh_buttons();
    status("Listening... say what Freefall should do.");
    let post = Post(ctl().main.0 as isize);
    std::thread::spawn(move || {
        let r = speech::listen_once(&language);
        *heard.lock().unwrap() = Some(r);
        post.post(WM_APP_SPEECH, 0);
    });
}

fn on_heard() {
    let Some(r) = with(|s| {
        s.listening = false;
        s.heard.lock().unwrap().take()
    })
    .flatten() else {
        return;
    };
    refresh_buttons();
    match r {
        Ok(text) => {
            set_text(ctl().request, &text);
            status(&format!("Heard: {text}"));
            if with(|s| s.settings.run_after_speech).unwrap_or(false) {
                start_run();
            }
        }
        Err(e) => {
            status("Could not hear you.");
            append(&[format!("Voice: {e}")]);
        }
    }
}

fn show_main() {
    let main = ctl().main;
    // SAFETY: shows and focuses our own window.
    unsafe {
        let _ = ShowWindow(main, SW_SHOW);
        let _ = ShowWindow(main, SW_RESTORE);
        let _ = SetForegroundWindow(main);
        let _ = SetFocus(Some(ctl().request));
    }
}

fn tray_data(main: HWND) -> NOTIFYICONDATAW {
    NOTIFYICONDATAW {
        cbSize: size_of::<NOTIFYICONDATAW>() as u32,
        hWnd: main,
        uID: 1,
        ..Default::default()
    }
}

fn copy_into(dst: &mut [u16], s: &str) {
    let room = dst.len().saturating_sub(1);
    let src: Vec<u16> = s.encode_utf16().take(room).chain([0]).collect();
    dst[..src.len()].copy_from_slice(&src);
}

unsafe fn add_tray(main: HWND, icon: HICON) {
    let mut d = tray_data(main);
    d.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    d.uCallbackMessage = WM_APP_TRAY;
    d.hIcon = icon;
    copy_into(&mut d.szTip, "Freefall: Ctrl+Alt+Space to talk");
    unsafe {
        let _ = Shell_NotifyIconW(NIM_ADD, &d);
    }
}

fn tray_note(title: &str, body: &str) {
    let mut d = tray_data(ctl().main);
    d.uFlags = NIF_INFO;
    d.dwInfoFlags = NIIF_INFO;
    copy_into(&mut d.szInfoTitle, title);
    copy_into(&mut d.szInfo, body);
    // SAFETY: updates our own tray icon.
    unsafe {
        let _ = Shell_NotifyIconW(NIM_MODIFY, &d);
    }
}

fn tray_menu() {
    let main = ctl().main;
    // SAFETY: a popup menu owned by our window, destroyed after use.
    unsafe {
        let Ok(menu) = CreatePopupMenu() else { return };
        let _ = AppendMenuW(menu, MF_STRING, ID_MENU_SHOW, w!("Open Freefall"));
        let _ = AppendMenuW(menu, MF_STRING, ID_MENU_TALK, w!("Talk\tCtrl+Alt+Space"));
        let _ = AppendMenuW(menu, MF_SEPARATOR, 0, PCWSTR::null());
        let _ = AppendMenuW(menu, MF_STRING, ID_MENU_EXIT, w!("Quit Freefall"));
        let mut pt = POINT::default();
        let _ = GetCursorPos(&mut pt);
        let _ = SetForegroundWindow(main);
        let _ = TrackPopupMenu(menu, TPM_RIGHTBUTTON, pt.x, pt.y, None, main, None);
        let _ = DestroyMenu(menu);
    }
}

fn quit() {
    stop_run();
    sync_settings();
    let main = ctl().main;
    // SAFETY: tears down our own window and tray icon.
    unsafe {
        let _ = UnregisterHotKey(Some(main), HOTKEY_TALK);
        let _ = Shell_NotifyIconW(NIM_DELETE, &tray_data(main));
        let _ = DestroyWindow(main);
    }
}

unsafe extern "system" fn wndproc(hwnd: HWND, msg: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    match msg {
        WM_SIZE => {
            if ctl().main == hwnd {
                layout();
            }
            LRESULT(0)
        }
        WM_GETMINMAXINFO => {
            let scale = with(|s| s.scale).unwrap_or(1.0);
            // SAFETY: Windows passes a valid MINMAXINFO for this message.
            let info = unsafe { &mut *(lparam.0 as *mut MINMAXINFO) };
            info.ptMinTrackSize = POINT {
                x: (520.0 * scale) as i32,
                y: (600.0 * scale) as i32,
            };
            LRESULT(0)
        }
        WM_COMMAND => {
            let id = (wparam.0 & 0xffff) as i32;
            let code = ((wparam.0 >> 16) & 0xffff) as u32;
            match (id, code) {
                (ID_RUN, BN_CLICKED_CODE) => start_run(),
                (ID_TALK, BN_CLICKED_CODE) => start_listening(),
                (ID_STOP, BN_CLICKED_CODE) => stop_run(),
                (ID_SAVEKEY, BN_CLICKED_CODE) => save_key(),
                (ID_CLEAR, BN_CLICKED_CODE) => set_text(ctl().output, ""),
                (ID_AUTORUN, BN_CLICKED_CODE) => sync_settings(),
                (ID_PROVIDER, CBN_SELCHANGE_CODE) => {
                    provider_changed();
                    sync_settings();
                }
                (ID_MODE | ID_LANG, CBN_SELCHANGE_CODE) => sync_settings(),
                _ if id as usize == ID_MENU_SHOW => show_main(),
                _ if id as usize == ID_MENU_TALK => {
                    show_main();
                    start_listening();
                }
                _ if id as usize == ID_MENU_EXIT => quit(),
                _ => {}
            }
            LRESULT(0)
        }
        WM_HOTKEY if wparam.0 as i32 == HOTKEY_TALK => {
            show_main();
            start_listening();
            LRESULT(0)
        }
        WM_APP_LINES => {
            let lines: Vec<String> = with(|s| s.lines.lock().unwrap().drain(..).collect()).unwrap_or_default();
            append(&lines);
            LRESULT(0)
        }
        WM_APP_DONE => {
            let lines: Vec<String> = with(|s| s.lines.lock().unwrap().drain(..).collect()).unwrap_or_default();
            append(&lines);
            let code = with(|s| {
                s.running = false;
                s.done.lock().unwrap().take()
            })
            .flatten()
            .flatten();
            let end = finished(code);
            append(&[end.to_string()]);
            status(end);
            refresh_buttons();
            // SAFETY: reads our own window's visibility.
            if !unsafe { IsWindowVisible(hwnd) }.as_bool() {
                tray_note("Freefall", end);
            }
            LRESULT(0)
        }
        WM_APP_SPEECH => {
            on_heard();
            LRESULT(0)
        }
        WM_APP_TRAY => {
            match (lparam.0 & 0xffff) as u32 {
                WM_LBUTTONUP | WM_LBUTTONDBLCLK => show_main(),
                WM_RBUTTONUP | WM_CONTEXTMENU => tray_menu(),
                _ => {}
            }
            LRESULT(0)
        }
        WM_CLOSE => {
            // Closing keeps Freefall in the tray, ready for Ctrl+Alt+Space.
            sync_settings();
            // SAFETY: hides our own window.
            unsafe {
                let _ = ShowWindow(hwnd, SW_HIDE);
            }
            let first = with(|s| !std::mem::replace(&mut s.tray_tip_shown, true)).unwrap_or(false);
            if first {
                tray_note(
                    "Freefall is still here",
                    "Press Ctrl+Alt+Space to talk, or right-click the tray icon to quit.",
                );
            }
            LRESULT(0)
        }
        WM_DESTROY => {
            with(|s| {
                // SAFETY: our own fonts, no longer used by any control.
                unsafe {
                    let _ = DeleteObject(HGDIOBJ(s.font.0));
                    let _ = DeleteObject(HGDIOBJ(s.bold.0));
                }
            });
            // SAFETY: ends the message loop.
            unsafe { PostQuitMessage(0) };
            LRESULT(0)
        }
        // SAFETY: default handling for everything else.
        _ => unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) },
    }
}

const BN_CLICKED_CODE: u32 = 0;
/// SS_ENDELLIPSIS (SystemServices in windows-rs): long status lines end in "...".
const SS_ENDELLIPSIS_BITS: u32 = 0x4000;
const CBN_SELCHANGE_CODE: u32 = 1;
