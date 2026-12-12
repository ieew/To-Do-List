import type { Priority } from './types';

export type TemplateDate = { kind: 'unset' } | { kind: 'absolute'; value: string } |
  { kind: 'relative'; offset_seconds: number };

interface NodePosition {
  node_id: string;
  parent_node_id: string | null;
}

export type EditableTemplateNode = NodePosition & (
  | { kind: 'checklist'; text: string; done: boolean; order: number }
  | {
    kind: 'task';
    title: string;
    branch_enabled: boolean;
    branch_view_default: 'list' | 'graph' | null;
    tag_ids: string[];
    fields: {
      notes?: string;
      priority?: Priority;
      assignee_id?: string | null;
      order?: number;
      branch_order?: number;
      start_at?: TemplateDate;
      due_at?: TemplateDate;
      remind_at?: TemplateDate;
    };
  }
);

export type TaskTemplateNode = Extract<EditableTemplateNode, { kind: 'task' }>;

export interface EditableTemplate {
  schema_version: 1;
  root_id: string;
  nodes: EditableTemplateNode[];
}

export function newTemplateNode(kind: EditableTemplateNode['kind'], parentId: string | null, id: string): EditableTemplateNode {
  const position = { node_id: id, parent_node_id: parentId };
  return kind === 'task'
    ? { ...position, kind, title: '', branch_enabled: true, branch_view_default: null, tag_ids: [], fields: {} }
    : { ...position, kind, text: '', done: false, order: 0 };
}

function record(value: unknown): Record<string, unknown> | null {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null;
}

/** 老模板缺省字段按服务端语义回填。无法识别的树禁止覆盖保存。 */
export function readEditableTemplate(definition: unknown): EditableTemplate | null {
  const data = record(definition);
  if (data?.schema_version !== 1 || !Array.isArray(data.nodes) || !data.nodes.length) return null;

  const nodes: EditableTemplateNode[] = [];
  const ids = new Set<string>();
  for (const value of data.nodes) {
    const raw = record(value);
    if (!raw || typeof raw.node_id !== 'string' || !raw.node_id || ids.has(raw.node_id)) return null;
    ids.add(raw.node_id);
    const parent = raw.parent_node_id;
    if (parent != null && typeof parent !== 'string') return null;
    if (raw.kind === 'task' && typeof raw.title === 'string') {
      const defaults = newTemplateNode('task', parent ?? null, raw.node_id) as TaskTemplateNode;
      nodes.push({
        ...defaults,
        title: raw.title,
        branch_enabled: raw.branch_enabled !== false,
        branch_view_default: raw.branch_view_default === 'graph' || raw.branch_view_default === 'list'
          ? raw.branch_view_default : null,
        tag_ids: Array.isArray(raw.tag_ids) ? raw.tag_ids.filter((id): id is string => typeof id === 'string') : [],
        fields: { ...(record(raw.fields) ?? {}) } as TaskTemplateNode['fields']
      });
    } else if (raw.kind === 'checklist' && typeof raw.text === 'string') {
      nodes.push({
        node_id: raw.node_id, parent_node_id: parent ?? null, kind: 'checklist',
        text: raw.text, done: raw.done === true, order: typeof raw.order === 'number' ? raw.order : 0
      });
    } else {
      return null;
    }
  }

  const roots = nodes.filter((node) => node.parent_node_id === null);
  if (roots.length !== 1 || roots[0].kind !== 'task' ||
      (data.root_id != null && data.root_id !== roots[0].node_id)) return null;
  const ordered = editorRows(nodes);
  if (ordered.length !== nodes.length) return null;
  return { schema_version: 1, root_id: roots[0].node_id, nodes: ordered.map(({ node }) => node) };
}

function siblingOrder(node: EditableTemplateNode): number {
  return node.kind === 'task' ? node.fields.branch_order ?? 0 : node.order;
}

export function orderedChildren(nodes: EditableTemplateNode[], parentId: string | null): EditableTemplateNode[] {
  return nodes.filter((node) => node.parent_node_id === parentId).sort((a, b) =>
    siblingOrder(a) - siblingOrder(b) ||
    Number(a.kind === 'task') - Number(b.kind === 'task') ||
    (a.node_id < b.node_id ? -1 : a.node_id === b.node_id ? 0 : 1)
  );
}

export function editorRows(nodes: EditableTemplateNode[], parentId: string | null = null, depth = 0):
  { node: EditableTemplateNode; depth: number }[] {
  return orderedChildren(nodes, parentId).flatMap((node) => [
    { node, depth },
    ...(node.kind === 'task' ? editorRows(nodes, node.node_id, depth + 1) : [])
  ]);
}

export function templateSubtree(nodes: EditableTemplateNode[], id: string): Set<string> {
  return new Set([id, ...editorRows(nodes, id).map(({ node }) => node.node_id)]);
}

function setOrder(node: EditableTemplateNode, order: number): EditableTemplateNode {
  return node.kind === 'checklist'
    ? { ...node, order }
    : { ...node, fields: { ...node.fields, branch_order: order } };
}

export function moveTemplateNode(
  nodes: EditableTemplateNode[], id: string, parentId: string, position?: number
): EditableTemplateNode[] {
  const child = nodes.find((node) => node.node_id === id);
  const parent = nodes.find((node) => node.node_id === parentId);
  if (!child?.parent_node_id || parent?.kind !== 'task' || templateSubtree(nodes, id).has(parentId)) return nodes;
  const siblings = orderedChildren(nodes, parentId).filter((node) => node.node_id !== id);
  siblings.splice(position ?? siblings.length, 0, { ...child, parent_node_id: parentId });
  const replacements = new Map(siblings.map((node, i) => [node.node_id, setOrder(node, i)]));
  return nodes.map((node) => replacements.get(node.node_id) ?? node);
}

export function appendTemplateNode(nodes: EditableTemplateNode[], node: EditableTemplateNode): EditableTemplateNode[] {
  const siblings = orderedChildren(nodes, node.parent_node_id);
  const last = siblings.at(-1);
  return [...nodes, setOrder(node, (last ? siblingOrder(last) : -1) + 1)];
}

export function validateTemplateEditor(name: string, definition: EditableTemplate): string | null {
  if (!name.trim()) return '请输入模板名称。';
  if (definition.nodes.length > 200) return '模板最多可包含 200 个节点。';
  const rows = editorRows(definition.nodes);
  if (rows.some(({ depth }) => depth >= 20)) return '模板最多可包含 20 层。';
  if (rows.some(({ node }) => !(node.kind === 'task' ? node.title : node.text).trim())) {
    return '请填写所有任务和步骤的名称。';
  }
  for (const { node } of rows) {
    if (node.kind !== 'task') continue;
    const values = [node.fields.start_at, node.fields.due_at, node.fields.remind_at];
    if (values.some((date) => date?.kind === 'absolute' && !Number.isFinite(Date.parse(date.value)))) {
      return '请为所有固定时间选择有效的日期。';
    }
    if (values.some((date) => date?.kind === 'relative' && !Number.isSafeInteger(date.offset_seconds))) {
      return '相对时间偏移必须是整数。';
    }
  }
  return null;
}
