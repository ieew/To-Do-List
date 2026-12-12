import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  skippableNodeOptions,
  templateErrorMessage,
  templateNodeOptions,
  templateOverrides,
  templatePreviewRows,
  templateRootTitle,
  templateSummaryLabel,
  taskTemplateDefinition,
  validateTemplateForm
} from '../src/lib/templates.ts';

/**
 * 「从模板新建」的纯函数测试。
 *
 * 模板定义由服务端校验，这里只测「定义 → 界面」这一层的确定性：
 * 节点排序与缩进、可跳过节点的范围、覆盖项的最小集合与错误码翻译。
 */

import {
  editorRows,
  moveTemplateNode,
  readEditableTemplate,
  templateSubtree,
  validateTemplateEditor
} from '../src/lib/template-editor.ts';

const definition = {
  schema_version: 1,
  root_id: 'n1',
  nodes: [
    { node_id: 'n1', parent_node_id: null, kind: 'task', title: '发布流程' },
    { node_id: 'n2', parent_node_id: 'n1', kind: 'task', title: '写文案' },
    { node_id: 'n3', parent_node_id: 'n1', kind: 'checklist', text: '检查拼写' },
    { node_id: 'n4', parent_node_id: 'n2', kind: 'task', title: '配图' },
    { node_id: 'n5', parent_node_id: 'n2', kind: 'checklist', text: '确认尺寸' }
  ]
};

test('templateNodeOptions：父先子后，深度决定缩进', () => {
  const rows = templateNodeOptions(definition);
  assert.deepEqual(
    rows.map((row) => `${row.depth}:${row.kind}:${row.id}:${row.title}`),
    [
      '0:task:n1:发布流程',
      '1:task:n2:写文案',
      '1:checklist:n3:检查拼写',
      '2:task:n4:配图',
      '2:checklist:n5:确认尺寸'
    ]
  );
});

test('templateNodeOptions：定义残缺时返回空数组而不是抛错', () => {
  assert.deepEqual(templateNodeOptions(null), []);
  assert.deepEqual(templateNodeOptions({}), []);
  assert.deepEqual(templateNodeOptions({ nodes: 'nope' }), []);
  // 缺标题的节点给占位文案，界面不会出现空白项。
  const rows = templateNodeOptions({ nodes: [{ node_id: 'a', kind: 'task' }] });
  assert.equal(rows.length, 1);
  assert.equal(rows[0].title, '（未命名任务）');
});

test('templateRootTitle：取深度 0 的节点标题', () => {
  assert.equal(templateRootTitle(definition), '发布流程');
  assert.equal(templateRootTitle({ nodes: [] }), '');
});

test('skippableNodeOptions：根节点不可跳过，步骤可单独选中', () => {
  const rows = skippableNodeOptions(definition);
  assert.deepEqual(
    rows.map((row) => row.id),
    ['n2', 'n3', 'n4', 'n5'],
    '非根节点均可勾选跳过'
  );
});

test('templateSummaryLabel：名字 + 修订 + 节点数', () => {
  assert.equal(
    templateSummaryLabel({ id: 't', name: '发布', revision: 3, nodeCount: 5, definition }),
    '发布（修订 3 · 5 个节点）'
  );
  assert.equal(
    templateSummaryLabel({ id: 't', name: '空', revision: 1, nodeCount: 0, definition }),
    '空（修订 1 · 空模板）'
  );
});

test('validateTemplateForm：模板与清单必填，标题长度受限', () => {
  assert.equal(validateTemplateForm({ templateId: 't1', listId: 'work' }), null);
  assert.equal(validateTemplateForm({ templateId: '', listId: 'work' }), '请先选择一个模板');
  assert.equal(validateTemplateForm({ templateId: 't1', listId: '  ' }), '请选择要放入的清单');
  assert.equal(
    validateTemplateForm({ templateId: 't1', listId: 'work', title: 'x'.repeat(501) }),
    '任务标题最长 500 个字符'
  );
});

test('templateOverrides：只带有效值，节点去重去空', () => {
  assert.deepEqual(templateOverrides({ templateId: 't1', listId: 'work' }), {}, '没有覆盖项是空对象');
  assert.deepEqual(
    templateOverrides({
      templateId: 't1',
      listId: 'work',
      title: '  今天的发布  ',
      priority: 'high',
      skipNodeIds: ['n4', ' n4 ', ''],
      deactivateNodeIds: []
    }),
    { title: '今天的发布', priority: 'high', skip_node_ids: ['n4'] },
    '标题去空白、节点去重、空数组省略'
  );
  assert.deepEqual(
    templateOverrides({ templateId: 't1', listId: 'work', priority: '' }),
    {},
    '空的优先级不进入覆盖项'
  );
});

test('templateErrorMessage：模板类错误码翻成中文', () => {
  assert.equal(
    templateErrorMessage('模板不存在或已被删除，请刷新模板列表（template_not_found）'),
    '模板不存在或已被删除，请刷新模板列表（template_not_found）',
    'Rust 已翻好的说明不重复拼接'
  );
  assert.equal(
    templateErrorMessage('revision_conflict'),
    '模板已被其他设备修改，请重新加载模板后再实例化（revision_conflict）'
  );
  assert.equal(
    templateErrorMessage(new Error('invalid_template')),
    '模板定义不合法（结构、字段或时间写法有误），请检查模板后再试（invalid_template）'
  );
  assert.equal(templateErrorMessage(''), '模板操作失败，请重试');
  assert.equal(templateErrorMessage('未知错误'), '未知错误');
});

test('模板预览按分支展开，关闭和省略分别继承', () => {
  const rows = templatePreviewRows(definition, ['n2'], [], true);
  assert.deepEqual(rows.map((row) => row.id), ['n1', 'n2', 'n4', 'n5', 'n3']);
  assert.deepEqual(rows.filter((row) => row.omitted).map((row) => row.id), ['n2', 'n4', 'n5']);
  const paused = templatePreviewRows(definition, [], ['n2'], true);
  assert.equal(paused.find((row) => row.id === 'n2').ownInactive, true);
  assert.equal(paused.find((row) => row.id === 'n4').parentInactive, true);
  assert.equal(paused.find((row) => row.id === 'n3').parentInactive, false);
  assert.equal(paused.some((row) => row.omitted), false);
});

test('保存任务为模板保留树、默认关闭状态和相对日期，清单步骤重新开始', () => {
  const root = {
    id: 'task-root', title: '发布流程', priority: 'high', notes: '上线当天',
    startAt: '2026-01-02T10:00:00Z', dueAt: '2026-01-03T10:00:00Z',
    subtasks: [{ id: 'step-root', text: '运行验证', done: true, order: 1 }]
  };
  const child = {
    id: 'task-child', parent_id: root.id, title: '补发公告',
    branch_enabled: false, branch_order: 2, subtasks: []
  };
  const saved = taskTemplateDefinition(root, [root, child], 'relative');
  assert.deepEqual(saved.nodes[0].fields.due_at, { kind: 'relative', offset_seconds: 86400 });
  assert.equal(saved.nodes[1].done, false);
  assert.equal(saved.nodes[2].parent_node_id, saved.root_id);
  assert.equal(saved.nodes[2].branch_enabled, false);
  assert.deepEqual(taskTemplateDefinition(root, [root], 'unset').nodes[0].fields.due_at, { kind: 'unset' });
});

test('模板编辑器保留节点默认值并正确重排混合子项', () => {
  const draft = readEditableTemplate({
    ...definition,
    nodes: definition.nodes.map((node) => node.node_id === 'n4'
      ? { ...node, branch_enabled: false, tag_ids: ['weekly'], fields: { due_at: { kind: 'relative', offset_seconds: 3600 } } }
      : node)
  });
  assert.equal(validateTemplateEditor('发布计划', draft), null);
  assert.deepEqual([...templateSubtree(draft.nodes, 'n2')].sort(), ['n2', 'n4', 'n5']);
  assert.strictEqual(moveTemplateNode(draft.nodes, 'n2', 'n4'), draft.nodes, '拒绝移动到自己的后代');
  const moved = moveTemplateNode(draft.nodes, 'n4', 'n1', 0);
  const first = editorRows(moved)[1].node;
  assert.equal(first.node_id, 'n4');
  assert.equal(first.parent_node_id, 'n1');
  assert.deepEqual(first.fields.due_at, { kind: 'relative', offset_seconds: 3600 });
  assert.deepEqual(first.tag_ids, ['weekly']);
  assert.equal(first.branch_enabled, false);
});
