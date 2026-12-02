// Device-local data only. Do not include these records in task IPC, exports, or sync.
export type LocalTaskAttachment =
  | { id: string; kind: 'image'; name: string; blob: Blob }
  | { id: string; kind: 'file'; name: string; path: string };

const DATABASE = 'todo-local-task-attachments';
const STORE = 'attachments-by-task';

function openDatabase(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DATABASE, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(STORE);
    request.onerror = () => reject(request.error);
    let blocked = false;
    request.onblocked = () => {
      blocked = true;
      reject(new Error('附件数据库被其他窗口占用'));
    };
    request.onsuccess = () => {
      const db = request.result;
      if (blocked) db.close();
      else resolve(db);
    };
  });
}

async function runTransaction<T>(
  mode: IDBTransactionMode,
  enqueue: (store: IDBObjectStore, watch: (request: IDBRequest) => void) => T,
): Promise<T> {
  const db = await openDatabase();
  try {
    return await new Promise<T>((resolve, reject) => {
      const transaction = db.transaction(STORE, mode);
      let requestError: DOMException | null = null;
      let result: T;
      transaction.oncomplete = () => resolve(result);
      transaction.onabort = () => reject(requestError ?? transaction.error ?? new Error('附件数据库事务已中止'));
      try {
        result = enqueue(transaction.objectStore(STORE), (request) => {
          request.addEventListener('error', () => { requestError ??= request.error; });
        });
      } catch (error) {
        transaction.abort();
        reject(error);
      }
    });
  } finally {
    db.close();
  }
}

/** Read a consistent snapshot; unknown task IDs map to empty lists. */
export async function loadTaskAttachmentsBatch(
  taskIds: readonly string[],
): Promise<Map<string, LocalTaskAttachment[]>> {
  if (!taskIds.length) return new Map();
  return runTransaction('readonly', (store, watch) => {
    const result = new Map<string, LocalTaskAttachment[]>();
    for (const taskId of new Set(taskIds)) {
      const request = store.get(taskId);
      watch(request);
      request.onsuccess = () => result.set(taskId, request.result ?? []);
    }
    return result;
  });
}

/** Atomically replace each supplied task's list; an empty list deletes its record. */
export async function saveTaskAttachmentsBatch(
  attachmentsByTask: ReadonlyMap<string, readonly LocalTaskAttachment[]>,
): Promise<void> {
  if (!attachmentsByTask.size) return;
  // Snapshot the caller's values before the first await; keep only local attachment fields.
  const records = Array.from(attachmentsByTask, ([taskId, attachments]) => ({
    taskId,
    attachments: attachments.map((attachment): LocalTaskAttachment => {
      const { id, name, kind } = attachment;
      return kind === 'image'
        ? { id, name, kind, blob: attachment.blob }
        : { id, name, kind, path: attachment.path };
    }),
  }));
  await runTransaction('readwrite', (store, watch) => {
    for (const { taskId, attachments } of records) {
      watch(attachments.length ? store.put(attachments, taskId) : store.delete(taskId));
    }
  });
}

export async function loadTaskAttachments(taskId: string): Promise<LocalTaskAttachment[]> {
  return (await loadTaskAttachmentsBatch([taskId])).get(taskId) ?? [];
}

export function saveTaskAttachments(taskId: string, attachments: readonly LocalTaskAttachment[]): Promise<void> {
  return saveTaskAttachmentsBatch(new Map([[taskId, attachments]]));
}
