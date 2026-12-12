use std::path::Path;
use std::time::{Duration, Instant};

use objc2::runtime::ProtocolObject;
use objc2_app_kit::NSPasteboard;
use objc2_foundation::{NSArray, NSURL};
use rune::{El, col, row, text};

use super::{ButtonKind, Paint, Ui, button, tr};

pub(super) struct Feedback {
    id: u64,
    at: Instant,
    result: Result<(), &'static str>,
}

impl Feedback {
    pub(super) fn expired(&self) -> bool {
        self.at.elapsed() >= Duration::from_secs(3)
    }
}

pub(super) fn actions(ui: &Ui, p: Paint, id: u64, menu: El) -> El {
    let feedback = ui.history.audio_copy.as_ref().filter(|copy| copy.id == id);
    let label = match feedback {
        Some(copy) if copy.result.is_ok() => tr("Copied"),
        _ => tr("Copy audio"),
    };
    let actions = row().center_y().gap(8.0).child(menu.shrink()).child(button(
        p,
        "history-copy-audio",
        label,
        ButtonKind::Secondary,
        move |ui, _| {
            let path = ui
                .history
                .store
                .as_ref()
                .and_then(|store| store.recording_path(id));
            let result = copy_file(&NSPasteboard::generalPasteboard(), path.as_deref());
            ui.history.audio_copy = Some(Feedback {
                id,
                at: Instant::now(),
                result,
            });
        },
    ));
    if let Some(error) = feedback.and_then(|copy| copy.result.err()) {
        return col().gap(6.0).child(actions).child(
            text(error)
                .font(super::super::controls::DESCRIPTION)
                .color(p.danger())
                .wrap(),
        );
    }
    actions
}

fn copy_file(clipboard: &NSPasteboard, path: Option<&Path>) -> Result<(), &'static str> {
    let file = path
        .filter(|path| path.is_file())
        .ok_or(tr("The recording is gone."))?;
    let url = NSURL::from_file_path(file).ok_or(tr("Could not copy audio."))?;
    let items = NSArray::from_retained_slice(&[ProtocolObject::from_retained(url)]);
    clipboard.clearContents();
    clipboard
        .writeObjects(&items)
        .then_some(())
        .ok_or(tr("Could not copy audio."))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn copies_a_file_url_and_leaves_it_alone_if_the_recording_disappears() {
        let clipboard = NSPasteboard::pasteboardWithUniqueName();
        let file = std::env::temp_dir().join(format!("Tiro #{}.wav", std::process::id()));
        std::fs::write(&file, b"").unwrap();
        copy_file(&clipboard, Some(&file)).unwrap();
        std::fs::remove_file(&file).unwrap();
        assert!(copy_file(&clipboard, Some(&file)).is_err());
        // SAFETY: AppKit's file URL pasteboard type is a constant.
        let url = clipboard
            .stringForType(unsafe { objc2_app_kit::NSPasteboardTypeFileURL })
            .unwrap();
        assert_eq!(
            NSURL::URLWithString(&url).unwrap().to_file_path(),
            Some(file)
        );
    }
}
