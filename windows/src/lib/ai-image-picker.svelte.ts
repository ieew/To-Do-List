import { store } from './store.svelte';

const MAX_IMAGES = 5;
const MAX_IMAGE_BYTES = 5 * 1024 * 1024;
const MAX_EDGE = 1568;

export interface AiImageItem {
  id: number;
  name: string;
  dataUrl: string;
}

/**
 * AI 助手的图片输入：选图、压缩、粘贴。
 *
 * 从 AiIntentModal 搬出来的：压缩要动 canvas / createImageBitmap / FileReader，
 * 与模态框的生命周期和渲染都无关。搬走后组件只剩交互绑定，压缩逻辑也可单独测。
 *
 * 图片只用于本次解析，不写入 op_log、不落盘、不参与同步。
 */
export class AiImagePicker {
  images = $state<AiImageItem[]>([]);
  /** `<input type="file">` 的引用，由模板 bind:this 注入。 */
  input = $state<HTMLInputElement | null>(null);
  readonly maxImages = MAX_IMAGES;

  pick(): void {
    if (!store.settings.aiImageInput) {
      store.showToast('图片输入已在设置中关闭', 'info');
      return;
    }
    this.input?.click();
  }

  async onFiles(event: Event): Promise<void> {
    const input = event.currentTarget as HTMLInputElement;
    if (input.files) await this.addFiles(Array.from(input.files));
    input.value = '';
  }

  async addFiles(files: File[]): Promise<void> {
    for (const file of files) {
      if (this.images.length >= MAX_IMAGES) {
        store.showToast(`最多添加 ${MAX_IMAGES} 张图片`, 'error');
        break;
      }
      if (!file.type.startsWith('image/')) continue;
      const dataUrl = await this.compress(file);
      if (!dataUrl) {
        store.showToast('图片过大或无法读取，请换一张', 'error');
        continue;
      }
      this.images = [
        ...this.images,
        { id: Date.now() + Math.random(), name: file.name || '粘贴的图片', dataUrl }
      ];
    }
  }

  remove(id: number): void {
    this.images = this.images.filter((item) => item.id !== id);
  }

  handlePaste(event: ClipboardEvent): void {
    if (!store.aiOpen) return;
    const files = Array.from(event.clipboardData?.files ?? []);
    if (files.length) {
      event.preventDefault();
      void this.addFiles(files);
    }
  }

  clear(): void {
    this.images = [];
  }

  private async compress(file: File): Promise<string | null> {
    try {
      const bitmap = await createImageBitmap(file);
      const scale = Math.min(1, MAX_EDGE / Math.max(bitmap.width, bitmap.height));
      const canvas = document.createElement('canvas');
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      const context = canvas.getContext('2d');
      if (!context) return null;
      context.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      bitmap.close?.();
      const blob = await new Promise<Blob | null>((resolve) =>
        canvas.toBlob(resolve, 'image/jpeg', 0.85)
      );
      if (!blob || blob.size > MAX_IMAGE_BYTES) return null;
      return await new Promise<string>((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(String(reader.result));
        reader.onerror = () => reject(reader.error);
        reader.readAsDataURL(blob);
      });
    } catch {
      return null;
    }
  }
}
