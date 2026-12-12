//! 本机设备密钥：Ed25519 密钥对的生成、持久化与签名。
//!
//! 服务端只保存公钥（`POST /v1/devices/key`），私钥种子只写入应用数据目录下的
//! 独立文件（`device_key.json`），不进数据库、不进 op 日志、不参与同步，也不写日志输出。
//! 设备执行重演轮次前用它对 `"{device_id}:{nonce}"` 签名换取短期持有证明。

use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

/// 密钥文件名。放在应用数据目录下，与数据库、备份文件同级。
pub const KEY_FILE_NAME: &str = "device_key.json";
/// 文件格式版本；字段变化时递增并在 `parse` 中拒绝未知版本。
pub const KEY_VERSION: u32 = 1;
/// Ed25519 种子长度。签名与服务端验签都按 32 字节处理。
pub const SEED_LEN: usize = 32;

/// 设备密钥相关错误。code 为英文（跨 IPC 边界），message 为中文。
#[derive(Debug, thiserror::Error)]
pub enum DeviceKeyError {
    #[error("设备密钥文件读写失败：{0}")]
    Io(String),
    #[error("设备密钥文件格式不正确，已拒绝使用")]
    Malformed,
    /// 种子推出的公钥与文件里记录的公钥不一致：文件被改过或损坏。
    /// 这种情况不能静默换个密钥，否则服务端登记的仍是旧公钥。
    #[error("设备密钥与登记的公钥不一致，请重新登记设备公钥")]
    Mismatch,
    #[error("系统随机源不可用：{0}")]
    Random(String),
}

impl DeviceKeyError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::Io(_) => "device_key_io",
            Self::Malformed => "device_key_malformed",
            Self::Mismatch => "device_key_mismatch",
            Self::Random(_) => "device_key_random",
        }
    }
}

/// 落盘结构。`seed` 是私钥种子，只允许出现在本文件里。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceKeyFile {
    pub version: u32,
    pub device_id: String,
    /// 64 位十六进制公钥，与 `POST /v1/devices/key` 的格式一致。
    pub public_key: String,
    /// 64 位十六进制种子（私钥材料），禁止写日志。
    pub seed: String,
    /// 上次成功登记时使用的服务端与账号，用于判断是否需要重新登记。
    #[serde(default)]
    pub server_url: Option<String>,
    #[serde(default)]
    pub user_id: Option<String>,
}

/// 内存中的设备密钥。`SigningKey` 内部已实现 Drop 清零（启用 zeroize feature）。
pub struct DeviceKey {
    device_id: String,
    public_key: String,
    signing: ed25519_dalek::SigningKey,
}

impl DeviceKey {
    /// 用系统 CSPRNG 生成种子。随机源失败时返回错误，绝不用时间等弱随机兜底。
    pub fn generate(device_id: &str) -> Result<Self, DeviceKeyError> {
        let mut seed = [0u8; SEED_LEN];
        getrandom::fill(&mut seed).map_err(|error| DeviceKeyError::Random(error.to_string()))?;
        Ok(Self::from_seed(device_id, &seed))
    }

    /// 从已有种子恢复；同一份种子必须得到同一把密钥。
    pub fn from_seed(device_id: &str, seed: &[u8]) -> Self {
        let mut bytes = [0u8; SEED_LEN];
        for (slot, byte) in bytes.iter_mut().zip(seed.iter()) {
            *slot = *byte;
        }
        let signing = ed25519_dalek::SigningKey::from_bytes(&bytes);
        let public_key = to_hex(signing.verifying_key().as_bytes());
        Self {
            device_id: device_id.to_string(),
            public_key,
            signing,
        }
    }

    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    pub fn public_key_hex(&self) -> &str {
        &self.public_key
    }

    /// 对任意消息签名，返回 128 位十六进制（64 字节），与服务端 `invalid_signature` 校验对齐。
    pub fn sign_hex(&self, message: &str) -> String {
        use ed25519_dalek::Signer;
        let signature = self.signing.sign(message.as_bytes());
        to_hex(&signature.to_bytes())
    }

    /// 导出落盘结构；`server_url` / `user_id` 记录最近一次成功登记的身份。
    pub fn to_file(&self, server_url: Option<&str>, user_id: Option<&str>) -> DeviceKeyFile {
        DeviceKeyFile {
            version: KEY_VERSION,
            device_id: self.device_id.clone(),
            public_key: self.public_key.clone(),
            seed: to_hex(self.signing.as_bytes()),
            server_url: server_url.map(|value| value.to_string()),
            user_id: user_id.map(|value| value.to_string()),
        }
    }

    /// 校验一份落盘内容：版本、hex 长度、公私钥一致性。
    pub fn from_file(file: &DeviceKeyFile) -> Result<Self, DeviceKeyError> {
        if file.version != KEY_VERSION {
            return Err(DeviceKeyError::Malformed);
        }
        let seed = from_hex(&file.seed).ok_or(DeviceKeyError::Malformed)?;
        if seed.len() != SEED_LEN {
            return Err(DeviceKeyError::Malformed);
        }
        let key = Self::from_seed(&file.device_id, &seed);
        if !key.public_key.eq_ignore_ascii_case(&file.public_key) {
            return Err(DeviceKeyError::Mismatch);
        }
        Ok(key)
    }
}

impl std::fmt::Debug for DeviceKey {
    /// 手写 Debug，避免私钥材料被任何 `{:?}`（含错误链、日志）打印出来。
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DeviceKey")
            .field("device_id", &self.device_id)
            .field("public_key", &self.public_key)
            .field("seed", &"<hidden>")
            .finish()
    }
}

/// 密钥文件路径。固定在应用数据目录，不随工作区或账号变化。
pub fn key_path(data_dir: &Path) -> PathBuf {
    data_dir.join(KEY_FILE_NAME)
}

/// 读取已有密钥；文件不存在返回 `Ok(None)`。
pub fn load(data_dir: &Path) -> Result<Option<(DeviceKey, DeviceKeyFile)>, DeviceKeyError> {
    let path = key_path(data_dir);
    let raw = match std::fs::read_to_string(&path) {
        Ok(raw) => raw,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(DeviceKeyError::Io(error.to_string())),
    };
    let file: DeviceKeyFile =
        serde_json::from_str(&raw).map_err(|_| DeviceKeyError::Malformed)?;
    let key = DeviceKey::from_file(&file)?;
    Ok(Some((key, file)))
}

/// 写入密钥文件：先写临时文件再原子改名，避免半写导致密钥不可用。
/// Unix 下收紧到 0600；Windows 依赖 `%APPDATA%` 的用户目录 ACL（见模块注释）。
pub fn save(data_dir: &Path, file: &DeviceKeyFile) -> Result<(), DeviceKeyError> {
    std::fs::create_dir_all(data_dir).map_err(|error| DeviceKeyError::Io(error.to_string()))?;
    let path = key_path(data_dir);
    let tmp = path.with_extension("json.tmp");
    let raw = serde_json::to_string_pretty(file).map_err(|_| DeviceKeyError::Malformed)?;
    std::fs::write(&tmp, raw).map_err(|error| DeviceKeyError::Io(error.to_string()))?;
    restrict_permissions(&tmp)?;
    std::fs::rename(&tmp, &path).map_err(|error| DeviceKeyError::Io(error.to_string()))?;
    Ok(())
}

#[cfg(unix)]
fn restrict_permissions(path: &Path) -> Result<(), DeviceKeyError> {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))
        .map_err(|error| DeviceKeyError::Io(error.to_string()))
}

/// Windows 上不做额外 ACL 收紧：文件位于 `%APPDATA%\todo-windows`，继承用户目录 ACL
/// （仅当前用户与管理员可读）。这是有意的取舍——引入 Win32 安全 API 会新增只能在
/// Windows 目标编译验证的代码路径，收益低于风险；如需更强保护应改为 DPAPI 封装。
#[cfg(not(unix))]
fn restrict_permissions(_path: &Path) -> Result<(), DeviceKeyError> {
    Ok(())
}

/// 小写十六进制编码。
pub fn to_hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(DIGITS[(byte >> 4) as usize] as char);
        out.push(DIGITS[(byte & 0x0f) as usize] as char);
    }
    out
}

/// 十六进制解码；长度奇数或出现非 hex 字符时返回 None。
pub fn from_hex(text: &str) -> Option<Vec<u8>> {
    let text = text.trim();
    if text.len() % 2 != 0 {
        return None;
    }
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(text.len() / 2);
    let mut index = 0;
    while index < bytes.len() {
        let high = hex_digit(bytes[index])?;
        let low = hex_digit(bytes[index + 1])?;
        out.push((high << 4) | low);
        index += 2;
    }
    Some(out)
}

fn hex_digit(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// RFC 8032 §7.1 TEST 1：种子 → 公钥 → 空消息签名，三者都必须逐字节一致。
    #[test]
    fn rfc8032_test_vector_1() {
        let seed = from_hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
            .expect("种子应是合法 hex");
        let key = DeviceKey::from_seed("win-test", &seed);
        assert_eq!(
            key.public_key_hex(),
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        );
        assert_eq!(
            key.sign_hex(""),
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155\
             5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        );
    }

    /// 服务端验签口径：签名消息是 `"{device_id}:{nonce}"`，本机签名必须能被公钥验过。
    #[test]
    fn signature_verifies_with_public_key() {
        let key = DeviceKey::generate("win-abcd").expect("应能生成密钥");
        let message = format!("{}:{}", key.device_id(), "nonce-abcdef0123456789");
        let signature = from_hex(&key.sign_hex(&message)).expect("签名应是合法 hex");
        let public = from_hex(key.public_key_hex()).expect("公钥应是合法 hex");

        let mut public_bytes = [0u8; 32];
        public_bytes.copy_from_slice(&public);
        let verifying =
            ed25519_dalek::VerifyingKey::from_bytes(&public_bytes).expect("公钥应有效");
        let mut signature_bytes = [0u8; 64];
        signature_bytes.copy_from_slice(&signature);
        let signature = ed25519_dalek::Signature::from_bytes(&signature_bytes);
        use ed25519_dalek::Verifier;
        assert!(verifying.verify(message.as_bytes(), &signature).is_ok());
        // 消息改一个字符就必须验签失败，避免前端拿错消息也算「通过」。
        assert!(verifying
            .verify(b"win-abcd:wrong", &signature)
            .is_err());
    }

    #[test]
    fn hex_roundtrip_and_rejects_garbage() {
        assert_eq!(to_hex(&[0x00, 0x0f, 0xa5, 0xff]), "000fa5ff");
        assert_eq!(from_hex("000FA5FF"), Some(vec![0x00, 0x0f, 0xa5, 0xff]));
        assert_eq!(from_hex("abc"), None);
        assert_eq!(from_hex("zz"), None);
        assert_eq!(from_hex(""), Some(Vec::new()));
    }

    #[test]
    fn file_roundtrip_keeps_key_identity() {
        let dir = std::env::temp_dir().join(format!("todo-devkey-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let key = DeviceKey::generate("win-roundtrip").expect("应能生成密钥");
        let file = key.to_file(Some("http://127.0.0.1:9"), Some("u-1"));
        save(&dir, &file).expect("应能写入密钥文件");

        let (loaded, loaded_file) = load(&dir).expect("应能读取").expect("文件应存在");
        assert_eq!(loaded.public_key_hex(), key.public_key_hex());
        assert_eq!(loaded.device_id(), "win-roundtrip");
        assert_eq!(loaded_file.server_url.as_deref(), Some("http://127.0.0.1:9"));
        // 同一消息两次签名结果相同，且与重新恢复的密钥一致。
        assert_eq!(loaded.sign_hex("a:b"), key.sign_hex("a:b"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn tampered_public_key_is_rejected() {
        let key = DeviceKey::generate("win-tamper").expect("应能生成密钥");
        let mut file = key.to_file(None, None);
        file.public_key = to_hex(&[0u8; 32]);
        assert!(matches!(
            DeviceKey::from_file(&file),
            Err(DeviceKeyError::Mismatch)
        ));
        file.public_key = key.public_key_hex().to_string();
        file.version = KEY_VERSION + 1;
        assert!(matches!(
            DeviceKey::from_file(&file),
            Err(DeviceKeyError::Malformed)
        ));
    }

    #[test]
    fn missing_file_is_not_an_error() {
        let dir = std::env::temp_dir().join(format!("todo-devkey-none-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        assert!(load(&dir).expect("不存在不是错误").is_none());
    }
}
