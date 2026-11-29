/* 登录层：登录与邀请码注册。 */
import { signIn, enterApp, toast } from './core.js';

const ERROR_TEXT = {
  invite_required: '注册需要邀请码，请向管理员索取。',
  invalid_invite_code: '邀请码无效或已被撤销。',
  invite_expired: '邀请码已过期。',
  invite_already_used: '该邀请码已被使用。',
  invalid_credentials: '用户名或密码不正确。',
  username_taken: '用户名已被占用。',
  invalid_username: '用户名需为 3–32 位字母、数字、下划线或连字符。',
  weak_password: '密码至少 8 位。',
  invalid_email: '邮箱格式不正确。',
  account_disabled: '账号已被停用，请联系管理员。',
  rate_limited: '尝试过于频繁，请稍后再试。',
};

let registering = false;

function elements() {
  return {
    form: document.getElementById('login-form'),
    submit: document.getElementById('login-submit'),
    toggle: document.getElementById('login-toggle'),
    inviteField: document.getElementById('login-invite-field'),
    invite: document.getElementById('login-invite'),
    errorBox: document.getElementById('login-error'),
    username: document.getElementById('login-username'),
    password: document.getElementById('login-password'),
  };
}

function showError(message) {
  const { errorBox } = elements();
  if (!errorBox) return;
  if (message) {
    errorBox.hidden = false;
    errorBox.textContent = message;
  } else {
    errorBox.hidden = true;
    errorBox.textContent = '';
  }
}

function setRegistering(next) {
  registering = next;
  const { submit, toggle, inviteField } = elements();
  inviteField.hidden = !registering;
  submit.textContent = registering ? '注册并登录' : '登录';
  toggle.textContent = registering ? '已有账号？返回登录' : '还没有账号？用邀请码注册';
  showError('');
}

export function bindLoginForm() {
  const { form, toggle } = elements();
  toggle.addEventListener('click', () => setRegistering(!registering));

  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    const { submit, invite, username, password } = elements();
    const name = username.value.trim();
    const pass = password.value;
    const code = invite.value.trim();
    if (!name || !pass) {
      showError('请填写用户名和密码。');
      return;
    }
    if (registering && !code) {
      showError('注册需要邀请码。');
      return;
    }
    showError('');
    submit.disabled = true;
    submit.textContent = registering ? '注册中…' : '登录中…';
    try {
      await signIn({ username: name, password: pass, inviteCode: code, register: registering });
      form.reset();
      setRegistering(false);
      await enterApp();
      toast('登录成功');
    } catch (err) {
      showError(ERROR_TEXT[err?.code] || err?.message || '操作失败，请稍后重试。');
    } finally {
      submit.disabled = false;
      submit.textContent = registering ? '注册并登录' : '登录';
    }
  });
}
