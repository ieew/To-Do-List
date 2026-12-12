import type { Priority, TemplateSummary } from './types';

/**
 * 「从模板新建」的纯函数层：解析模板定义里的节点、生成覆盖项、翻译错误码。
 *
 * 模板定义是服务端原样返回的 JSON，结构由服务端校验；这里只做界面需要的
 * 确定性整理（节点列表与缩进、覆盖项最小集合），不读时钟也不访问 IPC。
 */

/** 模板定义里的节点（任务或清单步骤）。 */
export interface TemplateNodeOption {
  id: string;
  title: string;
  depth: number;
  kind: 'task' | 'checklist';
}

type RawRecord = Record<string, unknown>;

function asRecord(value: unknown): RawRecord | null {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? (value as RawRecord)
    : null;
}

function asString(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

/**
 * 把定义里的 `nodes` 展开成「父先子后」的节点列表。
 *
 * 服务端要求模板是一棵单根树，所以按父链算深度即可；定义不合法时返回空数组，
 * 界面据此显示「这个模板没有可勾选的节点」而不是崩掉。
 */
export function templateNodeOptions(definition: unknown): TemplateNodeOption[] {
  const record = asRecord(definition);
  const nodes = record?.nodes;
  if (!Array.isArray(nodes)) return [];

  const byId = new Map<string, { id: string; parent: string | null; title: string; kind: 'task' | 'checklist' }>();
  for (const raw of nodes) {
    const node = asRecord(raw);
    if (!node) continue;
    const id = asString(node.node_id);
    if (!id) continue;
    const kind = node.kind === 'checklist' ? 'checklist' : 'task';
    const title = kind === 'checklist' ? asString(node.text) : asString(node.title);
    byId.set(id, {
      id,
      parent: typeof node.parent_node_id === 'string' ? node.parent_node_id : null,
      title: title || (kind === 'checklist' ? '（未命名步骤）' : '（未命名任务）'),
      kind
    });
  }

  const depthOf = (id: string): number => {
    let depth = 0;
    let current = byId.get(id)?.parent ?? null;
    // 定义本身无环（服务端已校验）；这里加个上限只是防御脏数据。
    while (current && depth < 64) {
      const node = byId.get(current);
      if (!node) break;
      depth += 1;
      current = node.parent;
    }
    return depth;
  };

  const ordered: TemplateNodeOption[] = [];
  // 父先子后：按深度稳定排序，同深度保持定义里的书写顺序。
  const rows = [...byId.values()].map((node, index) => ({
    node,
    index,
    depth: depthOf(node.id)
  }));
  rows.sort((left, right) => (left.depth !== right.depth ? left.depth - right.depth : left.index - right.index));
  for (const row of rows) {
    ordered.push({ id: row.node.id, title: row.node.title, depth: row.depth, kind: row.node.kind });
  }
  return ordered;
}

/** 模板根节点的标题；用不到时返回空串。 */
export function templateRootTitle(definition: unknown): string {
  const options = templateNodeOptions(definition);
  const root = options.find((option) => option.depth === 0);
  return root?.title ?? '';
}

/** 可勾选「本次不生成」的节点：根节点不能跳过（否则整棵树为空），步骤随父节点处理。 */
export function skippableNodeOptions(definition: unknown): TemplateNodeOption[] {
  return templateNodeOptions(definition).filter((option) => option.kind === 'task' && option.depth > 0);
}

/** 一行模板的展示文案：名字 + 修订号 + 节点数。 */
export function templateSummaryLabel(template: TemplateSummary): string {
  const nodes = template.nodeCount > 0 ? `${template.nodeCount} 个节点` : '空模板';
  return `${template.name}（修订 ${template.revision} · ${nodes}）`;
}

/** 「从模板新建」表单。 */
export interface TemplateForm {
  templateId: string;
  listId: string;
  /** 空表示沿用模板里的根标题。 */
  title?: string;
  priority?: Priority | '';
  skipNodeIds?: string[];
  deactivateNodeIds?: string[];
  activate?: boolean;
}

/** 表单校验：返回中文错误说明，合法时返回 null。 */
export function validateTemplateForm(form: TemplateForm): string | null {
  if (!form.templateId.trim()) return '请先选择一个模板';
  if (!form.listId.trim()) return '请选择要放入的清单';
  const title = (form.title ?? '').trim();
  if (title.length > 500) return '任务标题最长 500 个字符';
  return null;
}

/**
 * 覆盖项：只带真正有值的字段（服务端对多余字段是 `extra="forbid"`）。
 *
 * 与 Rust 侧 `templates::overrides_payload` 同规则：标题去空白后非空才发，
 * 优先级只接受 high / mid / low，节点 ID 去重去空。
 */
export function templateOverrides(form: TemplateForm): Record<string, unknown> {
  const overrides: Record<string, unknown> = {};
  const title = (form.title ?? '').trim();
  if (title) overrides.title = title;
  if (form.priority === 'high' || form.priority === 'mid' || form.priority === 'low') {
    overrides.priority = form.priority;
  }
  const skip = uniqueIds(form.skipNodeIds ?? []);
  if (skip.length > 0) overrides.skip_node_ids = skip;
  const deactivate = uniqueIds(form.deactivateNodeIds ?? []);
  if (deactivate.length > 0) overrides.deactivate_node_ids = deactivate;
  return overrides;
}

function uniqueIds(ids: string[]): string[] {
  const seen: string[] = [];
  for (const raw of ids) {
    const id = raw.trim();
    if (!id || seen.includes(id)) continue;
    seen.push(id);
  }
  return seen;
}

/** 模板接口错误码的中文说明（与 Rust `templates::error_hint` 同口径）。 */
const TEMPLATE_ERROR_HINTS: Record<string, string> = {
  invalid_template: '模板定义不合法（结构、字段或时间写法有误），请检查模板后再试',
  template_not_found: '模板不存在或已被删除，请刷新模板列表',
  revision_conflict: '模板已被其他设备修改，请重新加载模板后再实例化',
  template_too_large: '模板节点过多，一次实例化超出单次写入上限',
  unknown_list: '目标清单不存在或不属于当前工作区',
  entity_workspace_mismatch: '模板与目标清单不在同一工作区',
  auth_required: '请先在设置中登录云端账户',
  invalid_priority: '优先级只能是高 / 中 / 低'
};

/**
 * 把命令层抛出的错误翻成中文提示。
 *
 * Rust 侧已经返回「中文说明（code）」形式的字符串，这里只在码没被翻译时补齐，
 * 不重复拼接已经翻好的说明。
 */
export function templateErrorMessage(error: unknown): string {
  const text =
    typeof error === 'string'
      ? error
      : error instanceof Error
        ? error.message
        : typeof error === 'object' && error !== null && 'message' in error
          ? String((error as { message: unknown }).message)
          : String(error ?? '');
  for (const [code, hint] of Object.entries(TEMPLATE_ERROR_HINTS)) {
    if (!text.includes(code)) continue;
    return text.includes(hint) ? text : `${hint}（${code}）`;
  }
  return text || '模板操作失败，请重试';
}
