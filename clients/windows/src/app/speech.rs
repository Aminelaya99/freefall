//! Voice in: Windows speech recognition, one utterance per call.
//!
//! `Windows.Media.SpeechRecognition.SpeechRecognizer` with its default
//! dictation constraint. It needs a microphone ("Let desktop apps access
//! your microphone" under Privacy & security, Microphone) and, for dictation,
//! "Online speech recognition" under Privacy & security, Speech (Windows' own
//! speech service, not the model's company).
//! Only the recognized text reaches Freefall.

use windows::Globalization::Language;
use windows::Media::SpeechRecognition::{SpeechRecognitionResultStatus, SpeechRecognizer};
use windows::Win32::System::Com::{COINIT_MULTITHREADED, CoInitializeEx};
use windows::core::HSTRING;

/// The languages dictation supports here: (tag, display name).
pub fn languages() -> Vec<(String, String)> {
    let Ok(list) = SpeechRecognizer::SupportedTopicLanguages() else {
        return Vec::new();
    };
    let n = list.Size().unwrap_or(0);
    (0..n)
        .filter_map(|i| list.GetAt(i).ok())
        .filter_map(|l| Some((l.LanguageTag().ok()?.to_string(), l.DisplayName().ok()?.to_string())))
        .collect()
}

/// Listen once (Windows stops at the end of the sentence) and return the text.
/// Blocks: call it off the UI thread.
pub fn listen_once(language: &str) -> Result<String, String> {
    // SAFETY: COM for this worker thread; a second call on it is harmless.
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
    }
    let recognizer = if language.trim().is_empty() {
        SpeechRecognizer::new()
    } else {
        Language::CreateLanguage(&HSTRING::from(language.trim())).and_then(|l| SpeechRecognizer::Create(&l))
    }
    .map_err(|e| format!("speech recognition is not available: {}", e.message()))?;
    let compiled = recognizer
        .CompileConstraintsAsync()
        .and_then(|op| op.join())
        .map_err(|e| hint(format!("speech recognition could not start: {}", e.message())))?;
    if compiled.Status().map_err(|e| e.message())? != SpeechRecognitionResultStatus::Success {
        return Err(hint("speech recognition could not start for this language".into()));
    }
    let result = recognizer
        .RecognizeAsync()
        .and_then(|op| op.join())
        .map_err(|e| hint(format!("listening failed: {}", e.message())));
    let _ = recognizer.Close();
    let result = result?;
    let status = result.Status().map_err(|e| e.message())?;
    if status != SpeechRecognitionResultStatus::Success {
        return Err(hint(format!("listening stopped ({status:?})")));
    }
    let text = result.Text().map_err(|e| e.message())?.to_string();
    if text.trim().is_empty() {
        return Err("I did not hear anything. Click Talk and speak.".into());
    }
    Ok(text)
}

fn hint(e: String) -> String {
    format!(
        "{e}. Check Settings > Privacy & security > Speech (Online speech recognition on) and Microphone \
         (desktop apps allowed), and that the speech language is installed under Time & language > Speech."
    )
}
