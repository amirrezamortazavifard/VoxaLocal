use std::sync::Arc;
use tauri::{AppHandle, Emitter, State};

use crate::storage::SettingsRepository;
use crate::system::gemini::{
    enhance_text_with_gemini, test_gemini_api, ExecutionMode, ExecutionModePayload,
    GeminiPromptPreset, GeminiSettingsPublic, GeminiSettingsUpdate, GeminiState, GeminiTestResult,
    EXECUTION_MODE_KEY, GEMINI_SETTINGS_KEY,
};

pub const EXECUTION_MODE_CHANGED_EVENT: &str = "execution-mode://changed";

#[tauri::command]
pub fn get_gemini_settings(
    gemini: State<'_, Arc<GeminiState>>,
) -> Result<GeminiSettingsPublic, String> {
    Ok(gemini.public_settings())
}

#[tauri::command]
pub fn save_gemini_settings(
    app: AppHandle,
    settings: GeminiSettingsUpdate,
    gemini: State<'_, Arc<GeminiState>>,
    settings_repo: State<'_, Arc<SettingsRepository>>,
) -> Result<GeminiSettingsPublic, String> {
    let updated = gemini.apply_update(settings)?;
    let serialized = serde_json::to_string(&updated)
        .map_err(|e| format!("Failed to serialize Gemini settings: {e}"))?;
    settings_repo.set(GEMINI_SETTINGS_KEY, &serialized)?;
    let _ = app.emit(
        EXECUTION_MODE_CHANGED_EVENT,
        gemini.execution_mode_payload(),
    );
    Ok(updated.to_public())
}

#[tauri::command]
pub fn delete_gemini_api_key(
    app: AppHandle,
    gemini: State<'_, Arc<GeminiState>>,
    settings_repo: State<'_, Arc<SettingsRepository>>,
) -> Result<GeminiSettingsPublic, String> {
    let updated = gemini.clear_api_key();
    let serialized = serde_json::to_string(&updated)
        .map_err(|e| format!("Failed to serialize Gemini settings: {e}"))?;
    settings_repo.set(GEMINI_SETTINGS_KEY, &serialized)?;
    settings_repo.set(EXECUTION_MODE_KEY, "\"offline\"")?;
    let _ = app.emit(
        EXECUTION_MODE_CHANGED_EVENT,
        gemini.execution_mode_payload(),
    );
    Ok(updated.to_public())
}

#[tauri::command]
pub async fn test_gemini_connection(
    api_key: Option<String>,
    model: Option<String>,
    gemini: State<'_, Arc<GeminiState>>,
) -> Result<GeminiTestResult, String> {
    let snapshot = gemini.settings_snapshot();
    let effective_key = api_key
        .map(|k| k.trim().to_string())
        .filter(|k| !k.is_empty())
        .unwrap_or(snapshot.api_key);
    let effective_model = model
        .map(|m| m.trim().to_string())
        .filter(|m| !m.is_empty())
        .unwrap_or(snapshot.model);

    tauri::async_runtime::spawn_blocking(move || test_gemini_api(&effective_key, &effective_model))
        .await
        .map_err(|e| format!("Gemini test task failed: {e}"))
}

#[tauri::command]
pub fn get_execution_mode(
    gemini: State<'_, Arc<GeminiState>>,
) -> Result<ExecutionModePayload, String> {
    Ok(gemini.execution_mode_payload())
}

#[tauri::command]
pub fn set_execution_mode(
    app: AppHandle,
    mode: ExecutionMode,
    gemini: State<'_, Arc<GeminiState>>,
    settings_repo: State<'_, Arc<SettingsRepository>>,
) -> Result<ExecutionModePayload, String> {
    let payload = gemini.set_execution_mode(mode)?;
    let mode_json = serde_json::to_string(&mode)
        .map_err(|e| format!("Failed to serialize execution mode: {e}"))?;
    settings_repo.set(EXECUTION_MODE_KEY, &mode_json)?;
    let _ = app.emit(EXECUTION_MODE_CHANGED_EVENT, payload.clone());
    Ok(payload)
}

#[tauri::command]
pub async fn enhance_transcript_with_gemini(
    text: String,
    preset: Option<GeminiPromptPreset>,
    gemini: State<'_, Arc<GeminiState>>,
) -> Result<String, String> {
    let snapshot = gemini.settings_snapshot();
    if snapshot.api_key.trim().is_empty() {
        return Err("GEMINI_KEY_REQUIRED: No Gemini API key configured.".to_string());
    }
    let instruction = preset
        .unwrap_or(snapshot.preset)
        .instruction(&snapshot.custom_prompt);

    tauri::async_runtime::spawn_blocking(move || {
        enhance_text_with_gemini(&snapshot.api_key, &snapshot.model, &instruction, &text)
    })
    .await
    .map_err(|e| format!("Gemini enhancement task failed: {e}"))?
}
