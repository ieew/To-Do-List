//! 设计 token：1:1 映射现有 Tauri 版 `windows/src/styles/tokens.css`。
//!
//! 颜色用 u32 常量（配合 `rgb()`），尺寸用 f32 常量（配合 `px()`），
//! 这样 GPUI 与 Tauri 两版始终保持同一套视觉参数。

// ── 颜色 ────────────────────────────────────────────────────────────
pub const BG: u32 = 0xF8FAFC;
pub const CARD: u32 = 0xFFFFFF;
pub const SIDEBAR: u32 = 0xFAFBFC;
pub const HOVER: u32 = 0xF1F5F9;

pub const TEXT: u32 = 0x1F2937;
pub const TEXT_2: u32 = 0x6B7280;
pub const TEXT_3: u32 = 0x9CA3AF;

pub const BORDER: u32 = 0xE5E7EB;
pub const BORDER_2: u32 = 0xF1F5F9;

pub const PRIMARY: u32 = 0x3B82F6;
pub const PRIMARY_HOVER: u32 = 0x2563EB;
pub const PRIMARY_ACTIVE: u32 = 0x1D4ED8;
pub const PRIMARY_50: u32 = 0xEFF6FF;
pub const SUCCESS: u32 = 0x10B981;
pub const DANGER: u32 = 0xEF4444;
pub const WARNING: u32 = 0xF59E0B;

// ── 字号（tokens.css: --text-*）──────────────────────────────────────
pub const TEXT_XS: f32 = 11.0;
pub const TEXT_SM: f32 = 11.5;
pub const TEXT_BASE: f32 = 12.5;
pub const TEXT_MD: f32 = 13.5;
pub const TEXT_LG: f32 = 16.0;
pub const TEXT_XL: f32 = 19.0;
pub const TEXT_2XL: f32 = 28.0;

// ── 间距（4px 基准）─────────────────────────────────────────────────
pub const SPACE_1: f32 = 4.0;
pub const SPACE_2: f32 = 8.0;
pub const SPACE_3: f32 = 12.0;
pub const SPACE_4: f32 = 16.0;
pub const SPACE_5: f32 = 20.0;
pub const SPACE_6: f32 = 24.0;

// ── 圆角 ────────────────────────────────────────────────────────────
pub const RADIUS_4: f32 = 4.0;
pub const RADIUS_6: f32 = 6.0;
pub const RADIUS_8: f32 = 8.0;
pub const RADIUS_10: f32 = 10.0;
pub const RADIUS_12: f32 = 12.0;
pub const RADIUS_FULL: f32 = 999.0;

// ── 结构尺寸 ────────────────────────────────────────────────────────
pub const TITLEBAR_H: f32 = 44.0;
pub const SIDEBAR_W: f32 = 200.0;
pub const DRAWER_W: f32 = 320.0;

pub const SIZE_6: f32 = 6.0;
pub const SIZE_8: f32 = 8.0;
pub const SIZE_18: f32 = 18.0;
pub const SIZE_20: f32 = 20.0;
pub const SIZE_22: f32 = 22.0;
pub const SIZE_30: f32 = 30.0;
pub const SIZE_34: f32 = 34.0;
