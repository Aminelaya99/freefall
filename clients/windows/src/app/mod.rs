//! Freefall for Windows, the desktop app (`freefall-app.exe`).
//!
//! A window and a tray icon around the client, as the macOS menu bar app is
//! around its own: type or say a request, pick a model and its key, pick a
//! mode, and the app runs `freefall-windows.exe` (which starts the bundled
//! brain) with that request. Every safety rule stays in the client and the
//! brain: the app only builds the command line, keeps the settings and shows
//! the output.
//!
//! - settings: plain `key=value` lines in `%APPDATA%\Freefall\app-settings.txt`;
//!   never a key ([`Settings`]).
//! - keys: Windows Credential Manager, one generic credential per key
//!   variable (`Freefall/OPENROUTER_API_KEY`), handed only to the run, in its
//!   environment ([`creds`]).
//! - voice: Windows speech recognition (`Windows.Media.SpeechRecognition`),
//!   on this PC's speech service; the text, not the audio, becomes the request
//!   ([`speech`]).
//! - consent: before the first run the app says what is shared and with whom;
//!   once accepted for a model's company, runs pass `--yes` for it
//!   ([`consent_text`]).
//!
//! Everything that decides something lives here and is tested on any OS.

#[cfg(windows)]
pub mod creds;
#[cfg(windows)]
pub mod speech;
#[cfg(windows)]
pub mod ui;

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

/// A model provider the app offers: the brain's vendor prefix, the key
/// variable the brain reads, and a default model. Mirrors the macOS app
/// (app/Sources/FreefallCore/BrainLaunch.swift).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Provider {
    pub name: &'static str,
    pub vendor: &'static str,
    pub key_env: Option<&'static str>,
    pub default_model: &'static str,
    pub key_hint: &'static str,
    /// Who receives the screen and the request (the consent names them).
    pub company: &'static str,
}

impl Provider {
    /// The scripted Demo model replays a fixed script: dry run or guide only.
    pub fn scripted(&self) -> bool {
        self.vendor == "fake"
    }
    /// Runs on this PC: nothing leaves it.
    pub fn local(&self) -> bool {
        matches!(self.vendor, "fake" | "ollama")
    }
}

pub const PROVIDERS: &[Provider] = &[
    Provider {
        name: "OpenRouter",
        vendor: "openrouter",
        key_env: Some("OPENROUTER_API_KEY"),
        default_model: "anthropic/claude-haiku-5.5",
        key_hint: "One key for many models: openrouter.ai/keys",
        company: "OpenRouter",
    },
    Provider {
        name: "OpenAI",
        vendor: "openai",
        key_env: Some("OPENAI_API_KEY"),
        default_model: "gpt-6-luna",
        key_hint: "platform.openai.com/api-keys",
        company: "OpenAI",
    },
    Provider {
        name: "Anthropic",
        vendor: "anthropic",
        key_env: Some("ANTHROPIC_API_KEY"),
        default_model: "claude-haiku-5-5",
        key_hint: "console.anthropic.com/settings/keys",
        company: "Anthropic",
    },
    Provider {
        name: "Gemini",
        vendor: "gemini",
        key_env: Some("GEMINI_API_KEY"),
        default_model: "gemini-3.1-flash-lite",
        key_hint: "aistudio.google.com/apikey",
        company: "Google",
    },
    Provider {
        name: "DeepSeek",
        vendor: "deepseek",
        key_env: Some("DEEPSEEK_API_KEY"),
        default_model: "deepseek-flash",
        key_hint: "platform.deepseek.com/api_keys",
        company: "DeepSeek",
    },
    Provider {
        name: "Local",
        vendor: "ollama",
        key_env: None,
        default_model: "qwen3-vl:4b-instruct",
        key_hint: "Runs on this PC with Ollama, no key needed",
        company: "Ollama on this PC",
    },
    Provider {
        name: "Demo",
        vendor: "fake",
        key_env: None,
        default_model: "demo",
        key_hint: "A scripted model for a first look: no key, no network",
        company: "nobody (scripted demo)",
    },
];

pub fn provider(name: &str) -> &'static Provider {
    PROVIDERS
        .iter()
        .find(|p| p.name.eq_ignore_ascii_case(name))
        .unwrap_or(&PROVIDERS[PROVIDERS.len() - 1])
}

/// What the agent may do, in the words the app shows.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AppMode {
    /// Plans on the real screen, shows where it would act, acts nowhere.
    DryRun,
    /// Points at what to click; you click.
    Guide,
    /// Acts on one app's windows only, without moving your pointer.
    Background,
}

impl AppMode {
    pub const ALL: [AppMode; 3] = [AppMode::DryRun, AppMode::Guide, AppMode::Background];

    pub fn label(self) -> &'static str {
        match self {
            AppMode::DryRun => "Dry run: show what it would do",
            AppMode::Guide => "Guide: point, I click",
            AppMode::Background => "Act on one app (background)",
        }
    }
    pub fn flag(self) -> &'static str {
        match self {
            AppMode::DryRun => "dry-run",
            AppMode::Guide => "guide",
            AppMode::Background => "background",
        }
    }
    pub fn parse(s: &str) -> Option<Self> {
        AppMode::ALL.into_iter().find(|m| m.flag() == s)
    }
    pub fn index(self) -> usize {
        AppMode::ALL.iter().position(|m| *m == self).unwrap_or(0)
    }
}

/// What the app remembers between launches. Never a key.
#[derive(Debug, Clone, PartialEq)]
pub struct Settings {
    pub provider: String,
    pub model: String,
    pub mode: AppMode,
    /// The executable `--private` binds to (e.g. `notepad`); empty: full screen.
    pub target_app: String,
    /// Speech recognition language tag (`fr-FR`); empty: Windows' speech language.
    pub speech_language: String,
    /// Run a spoken request as soon as it is recognized.
    pub run_after_speech: bool,
    /// Companies the user accepted to send the screen to (see [`consent_text`]).
    pub accepted: BTreeSet<String>,
    /// Seconds a run may take before the client stops it.
    pub seconds: u64,
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            provider: "Demo".into(),
            model: String::new(),
            mode: AppMode::DryRun,
            target_app: String::new(),
            speech_language: String::new(),
            run_after_speech: true,
            accepted: BTreeSet::new(),
            seconds: 180,
        }
    }
}

impl Settings {
    pub fn provider(&self) -> &'static Provider {
        provider(&self.provider)
    }

    /// The model to run: the one typed, or the provider's default.
    pub fn model(&self) -> &str {
        let m = self.model.trim();
        if m.is_empty() { self.provider().default_model } else { m }
    }

    /// The brain's provider spec, `vendor:model`.
    pub fn spec(&self) -> String {
        format!("{}:{}", self.provider().vendor, self.model())
    }

    pub fn parse(text: &str) -> Settings {
        let mut s = Settings::default();
        for line in text.lines() {
            let Some((k, v)) = line.split_once('=') else { continue };
            let v = v.trim();
            match k.trim() {
                "provider" if PROVIDERS.iter().any(|p| p.name.eq_ignore_ascii_case(v)) => {
                    s.provider = provider(v).name.into()
                }
                "model" => s.model = v.into(),
                "mode" => s.mode = AppMode::parse(v).unwrap_or(AppMode::DryRun),
                "target_app" => s.target_app = clean_app_name(v),
                "speech_language" => s.speech_language = v.into(),
                "run_after_speech" => s.run_after_speech = v != "0",
                "accepted" => {
                    s.accepted = v
                        .split(',')
                        .map(str::trim)
                        .filter(|c| !c.is_empty())
                        .map(String::from)
                        .collect()
                }
                "seconds" => s.seconds = v.parse().unwrap_or(180).clamp(10, 3600),
                _ => {}
            }
        }
        s
    }

    pub fn serialize(&self) -> String {
        let accepted: Vec<&str> = self.accepted.iter().map(String::as_str).collect();
        format!(
            "provider={}\nmodel={}\nmode={}\ntarget_app={}\nspeech_language={}\nrun_after_speech={}\naccepted={}\nseconds={}\n",
            self.provider,
            one_line(&self.model),
            self.mode.flag(),
            self.target_app,
            one_line(&self.speech_language),
            if self.run_after_speech { 1 } else { 0 },
            accepted.join(","),
            self.seconds
        )
    }

    pub fn load(path: &Path) -> Settings {
        std::fs::read_to_string(path)
            .map(|t| Settings::parse(&t))
            .unwrap_or_default()
    }

    pub fn save(&self, path: &Path) -> std::io::Result<()> {
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        std::fs::write(path, self.serialize())
    }
}

fn one_line(s: &str) -> String {
    s.replace(['\r', '\n', ','], " ").trim().to_string()
}

/// `Notepad.exe`, `"notepad"`, ` notepad ` -> `notepad`: the client wants the
/// executable name without `.exe`.
pub fn clean_app_name(s: &str) -> String {
    let s = s.trim().trim_matches('"').trim();
    let s = s.rsplit(['\\', '/']).next().unwrap_or(s);
    let s = if s.to_ascii_lowercase().ends_with(".exe") {
        &s[..s.len() - 4]
    } else {
        s
    };
    s.chars()
        .filter(|c| c.is_alphanumeric() || matches!(c, '-' | '_' | '.'))
        .collect()
}

/// `%APPDATA%\Freefall\app-settings.txt`.
pub fn settings_path(appdata: Option<PathBuf>) -> Option<PathBuf> {
    Some(appdata?.join("Freefall").join("app-settings.txt"))
}

/// Why a run cannot start, in words for the user; None when it can.
pub fn check_run(s: &Settings, request: &str, key_saved: bool) -> Option<String> {
    let p = s.provider();
    if request.trim().is_empty() {
        return Some("Type or say what you want first.".into());
    }
    if p.key_env.is_some() && !key_saved {
        return Some(format!(
            "{} needs an API key. Paste it in Settings and click Save key. ({})",
            p.name, p.key_hint
        ));
    }
    if s.mode == AppMode::Background && s.target_app.is_empty() {
        return Some("\"Act on one app\" needs the app's name, for example notepad or chrome.".into());
    }
    if p.scripted() && s.mode == AppMode::Background {
        return Some("The Demo model only shows a dry run or guides. Pick a real model to act.".into());
    }
    None
}

/// The arguments for `freefall-windows.exe`. `yes`: the user accepted the
/// recipients in the app (see [`consent_text`]).
pub fn client_args(s: &Settings, request: &str, yes: bool) -> Vec<String> {
    let mut a = vec![
        "--text".to_string(),
        request.trim().to_string(),
        "--mode".into(),
        s.mode.flag().into(),
        "--seconds".into(),
        s.seconds.to_string(),
    ];
    if !s.target_app.is_empty() {
        a.push("--private".into());
        a.push(s.target_app.clone());
    }
    if yes {
        a.push("--yes".into());
    }
    a
}

/// The environment the run gets: the planner spec and, for a keyed provider,
/// its key under the variable the brain reads. Nothing else is added.
pub fn client_env(s: &Settings, key: Option<String>) -> Vec<(String, String)> {
    let mut env = vec![("FREEFALL_PROVIDER".to_string(), s.spec())];
    if let (Some(name), Some(key)) = (s.provider().key_env, key) {
        env.push((name.to_string(), key));
    }
    env
}

/// The question asked before the first run with a company: what is shared,
/// with whom, and how to stop.
pub fn consent_text(s: &Settings) -> String {
    let p = s.provider();
    let what = if s.target_app.is_empty() {
        "your full screen".to_string()
    } else {
        format!("only the windows of {}", s.target_app)
    };
    let whom = if p.local() {
        format!("They stay on this PC ({}).", p.company)
    } else {
        format!(
            "Screenshots of {what} and your request are sent to {} to plan the steps (model {}).",
            p.company,
            s.model()
        )
    };
    format!(
        "While a request runs, Freefall captures {what} and reads the app's controls (never password fields).\n\n{whom}\n\n\
         Windows draws a yellow border around what is shared. Press Esc twice, or click Stop, to stop everything.\n\n\
         Allow Freefall to share this with {}?",
        p.company
    )
}

/// Output lines the app shows: the client's stdout and stderr, minus the
/// noise of a healthy run.
pub fn shown(line: &str) -> Option<String> {
    let t = line.trim_end();
    if t.trim().is_empty() {
        return None;
    }
    Some(
        t.strip_prefix("error: ")
            .map(|e| format!("Error: {e}"))
            .unwrap_or_else(|| t.to_string()),
    )
}

/// A one-line status for the end of a run, from the client's exit code
/// (clients/windows/README.md).
pub fn finished(code: Option<i32>) -> &'static str {
    match code {
        Some(0) => "Done.",
        Some(1) => "Stopped: see the reason above.",
        Some(2) => "The request could not start (bad settings).",
        Some(3) => "Another Freefall is running and refused this run.",
        Some(_) => "Stopped.",
        None => "Stopped.",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_round_trip_and_never_hold_a_key() {
        let mut s = Settings {
            provider: "OpenAI".into(),
            model: "gpt-6-luna".into(),
            mode: AppMode::Background,
            target_app: "notepad".into(),
            speech_language: "fr-FR".into(),
            run_after_speech: false,
            seconds: 90,
            ..Settings::default()
        };
        s.accepted.insert("OpenAI".into());
        let text = s.serialize();
        assert_eq!(Settings::parse(&text), s);
        assert!(!text.to_lowercase().contains("key="));
    }

    #[test]
    fn unknown_or_broken_settings_fall_back() {
        let s = Settings::parse("provider=Nope\nmode=drive\nseconds=x\ngarbage\n");
        assert_eq!(s.provider, "Demo");
        assert_eq!(s.mode, AppMode::DryRun, "drive is never offered");
        assert_eq!(s.seconds, 180);
    }

    #[test]
    fn the_spec_uses_the_default_model_when_none_is_typed() {
        let s = Settings {
            provider: "OpenRouter".into(),
            ..Settings::default()
        };
        assert_eq!(s.spec(), "openrouter:anthropic/claude-haiku-5.5");
        let s = Settings {
            provider: "Anthropic".into(),
            model: " claude-opus-5-5 ".into(),
            ..Settings::default()
        };
        assert_eq!(s.spec(), "anthropic:claude-opus-5-5");
    }

    #[test]
    fn app_names_are_cleaned() {
        assert_eq!(clean_app_name("Notepad.exe"), "Notepad");
        assert_eq!(
            clean_app_name(r#""C:\Program Files\Google\Chrome\chrome.exe""#),
            "chrome"
        );
        assert_eq!(clean_app_name(" notepad & calc "), "notepadcalc");
        assert_eq!(clean_app_name(""), "");
    }

    #[test]
    fn runs_are_checked_before_they_start() {
        let mut s = Settings {
            provider: "OpenAI".into(),
            ..Settings::default()
        };
        assert!(check_run(&s, "  ", true).unwrap().contains("Type or say"));
        assert!(check_run(&s, "open notepad", false).unwrap().contains("API key"));
        assert!(check_run(&s, "open notepad", true).is_none());
        s.mode = AppMode::Background;
        assert!(check_run(&s, "type hi", true).unwrap().contains("app's name"));
        s.target_app = "notepad".into();
        assert!(check_run(&s, "type hi", true).is_none());
        let demo = Settings {
            mode: AppMode::Background,
            target_app: "notepad".into(),
            ..Settings::default()
        };
        assert!(check_run(&demo, "type hi", false).unwrap().contains("Demo"));
    }

    #[test]
    fn the_client_gets_the_request_mode_and_target() {
        let s = Settings {
            provider: "Gemini".into(),
            mode: AppMode::Background,
            target_app: "notepad".into(),
            seconds: 60,
            ..Settings::default()
        };
        assert_eq!(
            client_args(&s, " type hello ", true),
            [
                "--text",
                "type hello",
                "--mode",
                "background",
                "--seconds",
                "60",
                "--private",
                "notepad",
                "--yes"
            ]
        );
        let args = client_args(&Settings::default(), "scroll down", false);
        assert!(!args.contains(&"--yes".to_string()));
        assert!(!args.contains(&"--private".to_string()));
        // The CLI parser accepts what the app builds.
        let parsed = freefall_client_core::runner::parse_args(&args).unwrap();
        assert_eq!(parsed.text.as_deref(), Some("scroll down"));
        assert!(freefall_client_core::runner::parse_args(&client_args(&s, "x", true)).is_ok());
    }

    #[test]
    fn only_the_selected_providers_key_is_passed() {
        let s = Settings {
            provider: "Anthropic".into(),
            ..Settings::default()
        };
        let env = client_env(&s, Some("sk-test".into()));
        assert_eq!(
            env[0],
            ("FREEFALL_PROVIDER".into(), "anthropic:claude-haiku-5-5".into())
        );
        assert_eq!(env[1], ("ANTHROPIC_API_KEY".into(), "sk-test".into()));
        assert_eq!(
            client_env(&Settings::default(), Some("sk".into())).len(),
            1,
            "Demo gets no key"
        );
    }

    #[test]
    fn the_consent_names_what_and_whom() {
        let s = Settings {
            provider: "OpenAI".into(),
            ..Settings::default()
        };
        let t = consent_text(&s);
        assert!(t.contains("full screen") && t.contains("OpenAI") && t.contains("Esc twice"));
        let s = Settings {
            provider: "Local".into(),
            target_app: "notepad".into(),
            ..Settings::default()
        };
        let t = consent_text(&s);
        assert!(t.contains("only the windows of notepad") && t.contains("stay on this PC"));
    }

    #[test]
    fn output_lines_and_exit_codes_read_plainly() {
        assert_eq!(shown("error: no key").as_deref(), Some("Error: no key"));
        assert_eq!(shown("   "), None);
        assert_eq!(finished(Some(0)), "Done.");
        assert!(finished(Some(3)).contains("Another Freefall"));
    }
}
