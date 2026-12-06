/**
 * AI 页面的剪贴板暂存。
 *
 * Windows 端没有跨设备剪贴板同步，所以这里不是隐私防护，而是**不污染用户剪贴板**：
 * 打开网页通道时把用户原本复制的内容暂存起来并清空，用完（关闭面板 / 切回 API 通道）
 * 再原样放回，用户切出去粘贴时拿到的还是自己原来那份。
 *
 * 与安卓的区别：安卓要把“别同步出去”交给输入法插件执行，这里全部在进程内完成，
 * 不依赖任何外部组件，也不会出现“看起来隔离了其实没有”的情况。
 *
 * 设计约束：
 * - 只暂存文本。图片/文件无法安全保存还原，遇到时放弃隔离并如实告知调用方。
 * - 只在进入时读一次原内容，重复进入不覆盖，否则会把 AI 内容误存成用户原件。
 * - 任何异常都不能让面板打不开：拿不到剪贴板就当没隔离，照常可用。
 */

import { readText, writeText } from '@tauri-apps/plugin-clipboard-manager';
import { isTauri } from './ipc';

type ClipApi = {
  read: () => Promise<string>;
  write: (text: string) => Promise<void>;
};

const tauriClipboard: ClipApi = {
  read: () => readText(),
  write: (text: string) => writeText(text)
};

const browserClipboard: ClipApi = {
  read: () => navigator.clipboard.readText(),
  write: (text: string) => navigator.clipboard.writeText(text)
};

export type StashResult =
  /** 已隔离：原内容已暂存、剪贴板已清空。 */
  | { status: 'isolated' }
  /** 没有需要暂存的内容：剪贴板本来就是空的，直接进入隔离。 */
  | { status: 'empty' }
  /** 读不到剪贴板（权限被拒等）：不隔离，调用方按普通模式继续。 */
  | { status: 'unavailable' };

export class ClipboardStash {
  /** 用户原剪贴板文本；null 表示当前没有进行中的暂存。 */
  private original: string | null = null;
  /** 是否真的动过剪贴板；false 时不需要还原，避免无谓写入。 */
  private touched = false;
  private readonly api: ClipApi;

  constructor(api: ClipApi = isTauri ? tauriClipboard : browserClipboard) {
    this.api = api;
  }

  get active(): boolean {
    return this.original !== null;
  }

  /** 进入隔离：暂存原内容并清空。重复调用不会覆盖已暂存的内容。 */
  async begin(): Promise<StashResult> {
    if (this.original !== null) return { status: 'isolated' };
    let original: string;
    try {
      original = await this.api.read();
    } catch {
      return { status: 'unavailable' };
    }
    this.original = original;
    if (!original) {
      // 本来就是空的：记下状态但不写剪贴板，退出时也不用还原。
      this.touched = false;
      return { status: 'empty' };
    }
    try {
      await this.api.write('');
      this.touched = true;
    } catch {
      // 清不掉就当作没隔离，保持原件不动，比留下半截状态好。
      this.original = null;
      this.touched = false;
      return { status: 'unavailable' };
    }
    return { status: 'isolated' };
  }

  /** 退出隔离：把原内容放回去。返回是否真的还原过。 */
  async end(): Promise<boolean> {
    if (this.original === null) return false;
    const original = this.original;
    const touched = this.touched;
    this.original = null;
    this.touched = false;
    if (!touched) return false;
    try {
      await this.api.write(original);
      return true;
    } catch {
      return false;
    }
  }
}
