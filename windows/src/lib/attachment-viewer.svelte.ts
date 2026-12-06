/**
 * 附件查看器的全局状态。
 *
 * 查看器挂在主窗口根部，图片用已有的 Blob URL 立即显示；
 * 本地图片与 PDF 由 Rust 校验后加入 asset 协议白名单再加载。
 */
export type AttachmentViewerItem =
  | { kind: 'image'; name: string; src?: string; path?: string }
  | { kind: 'pdf'; name: string; path: string };

let current = $state<AttachmentViewerItem | null>(null);

export const attachmentViewer = {
  get item(): AttachmentViewerItem | null {
    return current;
  },
  open(item: AttachmentViewerItem): void {
    current = item;
  },
  close(): void {
    current = null;
  }
};
