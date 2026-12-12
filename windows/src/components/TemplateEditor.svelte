<script lang="ts">
  import { ArrowDown, ArrowUp, CheckSquare, GitBranch, Plus, Trash2 } from 'lucide-svelte';
  import { untrack } from 'svelte';
  import { ipc } from '../lib/ipc';
  import { store } from '../lib/store.svelte';
  import {
    appendTemplateNode,
    editorRows,
    moveTemplateNode,
    newTemplateNode,
    orderedChildren,
    readEditableTemplate,
    templateSubtree,
    validateTemplateEditor,
    type EditableTemplate,
    type EditableTemplateNode
  } from '../lib/template-editor';
  import { templateErrorMessage } from '../lib/templates';
  import type { TemplateSummary } from '../lib/types';
  import TemplateDateField from './TemplateDateField.svelte';

  interface Props {
    workspaceId: string;
    source: TemplateSummary | null;
    copy: boolean;
    onCancel: () => void;
    onSaved: (id: string) => void;
  }

  let { workspaceId, source, copy, onCancel, onSaved }: Props = $props();
  const rootId = 'root';
  const initialWorkspace = untrack(() => workspaceId);
  const initial = untrack(() => source
    ? readEditableTemplate(source.definition)
    : { schema_version: 1 as const, root_id: rootId, nodes: [newTemplateNode('task', null, rootId)] });
  let definition = $state<EditableTemplate | null>(initial);
  let selectedId = $state(initial?.root_id ?? '');
  let name = $state(untrack(() => source ? (copy ? `${source.name.slice(0, 57)} 副本` : source.name) : ''));
  let deleting = $state<string | null>(null);
  let saving = $state(false);
  let error = $state('');
  let attempt: { body: string; id: string } | null = null;

  const rows = $derived(editorRows(definition?.nodes ?? []));
  const node = $derived(definition?.nodes.find((item) => item.node_id === selectedId));
  const excluded = $derived(templateSubtree(definition?.nodes ?? [], selectedId));
  const siblings = $derived(node?.parent_node_id ? orderedChildren(definition?.nodes ?? [], node.parent_node_id) : []);
  const index = $derived(siblings.findIndex((item) => item.node_id === selectedId));
  const missingTags = $derived(node?.kind === 'task'
    ? node.tag_ids.filter((id) => !store.userTags.some((tag) => tag.id === id)) : []);

  function select(id: string): void {
    selectedId = id;
    deleting = null;
  }

  function add(kind: EditableTemplateNode['kind']): void {
    if (!definition || !node || definition.nodes.length >= 200) return;
    const parent = node.kind === 'task' ? node.node_id : node.parent_node_id;
    const created = newTemplateNode(kind, parent, crypto.randomUUID());
    definition.nodes = appendTemplateNode(definition.nodes, created);
    select(created.node_id);
  }

  function move(parentId: string, position?: number): void {
    if (definition && node) definition.nodes = moveTemplateNode(definition.nodes, node.node_id, parentId, position);
  }

  function remove(): void {
    if (!definition || !node?.parent_node_id) return;
    if (deleting !== node.node_id) {
      deleting = node.node_id;
      return;
    }
    const parent = node.parent_node_id;
    const removed = excluded;
    definition.nodes = definition.nodes.filter((item) => !removed.has(item.node_id));
    select(parent);
  }

  async function save(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    if (!definition || saving) return;
    if (initialWorkspace !== workspaceId) {
      error = '工作区已切换，请重新打开编辑器。';
      return;
    }
    error = validateTemplateEditor(name, definition) ?? '';
    if (error) return;
    const body = {
      workspace_id: workspaceId,
      name: name.trim(),
      definition: $state.snapshot(definition),
      ...(source && !copy ? { template_id: source.id, expected_revision: source.revision } : {})
    };
    const key = JSON.stringify(body);
    if (attempt?.body !== key) attempt = { body: key, id: crypto.randomUUID() };
    saving = true;
    try {
      const saved = await ipc.templateSave({ ...body, command_id: attempt.id });
      onSaved(saved.template_id);
    } catch (problem) {
      error = templateErrorMessage(problem);
    } finally {
      saving = false;
    }
  }
</script>

<form class="editor" onsubmit={save}>
  {#if definition}
    <fieldset disabled={saving}>
      <label class="field">
        模板名称
        <input required maxlength={60} bind:value={name} />
      </label>

      <div class="editor-layout">
        <div class="node-picker">
          <div class="node-list" aria-label="模板结构" role="group">
            {#each rows as row (row.node.node_id)}
              <button type="button" class="node-option" class:selected={row.node.node_id === selectedId}
                aria-pressed={row.node.node_id === selectedId}
                style="--template-level:{Math.min(row.depth, 4)}"
                onclick={() => select(row.node.node_id)}>
                {#if row.node.kind === 'task'}<GitBranch size={14} />{:else}<CheckSquare size={14} />{/if}
                <span>{(row.node.kind === 'task' ? row.node.title : row.node.text) || (row.node.kind === 'task' ? '未命名任务' : '未命名步骤')}</span>
              </button>
            {/each}
          </div>
          <div class="editor-actions">
            <button class="btn" type="button" disabled={definition.nodes.length >= 200 || !node}
              onclick={() => add('task')}><Plus size={13} /> 子任务</button>
            <button class="btn" type="button" disabled={definition.nodes.length >= 200 || !node}
              onclick={() => add('checklist')}><Plus size={13} /> 清单步骤</button>
          </div>
        </div>

        {#if node}
          <div class="node-fields">
            {#if node.parent_node_id}
              <div class="node-position">
                <label class="field">所属任务
                  <select value={node.parent_node_id} onchange={(event) => move(event.currentTarget.value)}>
                    {#each rows.filter((row) => row.node.kind === 'task' && !excluded.has(row.node.node_id)) as row (row.node.node_id)}
                      <option value={row.node.node_id}>{row.node.kind === 'task' ? row.node.title || '未命名任务' : ''}</option>
                    {/each}
                  </select>
                </label>
                <button class="btn" type="button" aria-label="同级上移" disabled={index <= 0}
                  onclick={() => node?.parent_node_id && move(node.parent_node_id, index - 1)}><ArrowUp size={14} /></button>
                <button class="btn" type="button" aria-label="同级下移" disabled={index < 0 || index >= siblings.length - 1}
                  onclick={() => node?.parent_node_id && move(node.parent_node_id, index + 1)}><ArrowDown size={14} /></button>
              </div>
            {/if}
            {#if node.kind === 'checklist'}
              <label class="field">步骤名称<input required maxlength={2000} bind:value={node.text} /></label>
              <label class="check"><input type="checkbox" bind:checked={node.done} /> 默认已勾选</label>
            {:else}
              {@const task = node}
              <label class="field">任务标题<input required maxlength={500} bind:value={task.title} /></label>
              <label class="field">备注<textarea rows={2} maxlength={20000} bind:value={task.fields.notes}></textarea></label>
              <div class="field-grid">
                <label class="field">优先级
                  <select bind:value={task.fields.priority}>
                    <option value={undefined}>默认</option>
                    <option value="high">高</option><option value="mid">中</option><option value="low">低</option>
                  </select>
                </label>
                <label class="field">负责人
                  <select bind:value={task.fields.assignee_id}>
                    <option value={null}>未指定</option>
                    {#if task.fields.assignee_id && !store.members.some((member) => member.id === task.fields.assignee_id)}
                      <option value={task.fields.assignee_id}>已离开工作区</option>
                    {/if}
                    {#each store.members as member (member.id)}
                      <option value={member.id}>{member.name}</option>
                    {/each}
                  </select>
                </label>
                <label class="field">默认视图
                  <select bind:value={task.branch_view_default}>
                    <option value={null}>沿用个人默认</option><option value="list">列表</option><option value="graph">流程图</option>
                  </select>
                </label>
                <label class="check"><input type="checkbox" bind:checked={task.branch_enabled} /> 默认启用分支</label>
              </div>
              {#if store.userTags.length || missingTags.length}
                <div class="field">
                  <span>标签</span>
                  <div class="tag-options">
                    {#each store.userTags as tag (tag.id)}
                      <label class="check"><input type="checkbox" bind:group={task.tag_ids} value={tag.id} /> {tag.name}</label>
                    {/each}
                    {#each missingTags as id (id)}
                      <button class="btn" type="button" onclick={() => task.tag_ids = task.tag_ids.filter((item) => item !== id)}>
                        移除失效标签
                      </button>
                    {/each}
                  </div>
                </div>
              {/if}
              {#key task.node_id}
                <div class="field-grid">
                  <TemplateDateField label="开始时间" value={task.fields.start_at}
                    onchange={(value) => task.fields.start_at = value} />
                  <TemplateDateField label="截止时间" value={task.fields.due_at}
                    onchange={(value) => task.fields.due_at = value} />
                  <TemplateDateField label="提醒时间" value={task.fields.remind_at}
                    onchange={(value) => task.fields.remind_at = value} />
                </div>
              {/key}
            {/if}
            {#if node.parent_node_id}
              <button type="button" class="btn remove" onclick={remove}>
                <Trash2 size={13} />
                {deleting === node.node_id ? (excluded.size > 1 ? `确认移除这 ${excluded.size} 项` : '确认移除') :
                  (excluded.size > 1 ? '移除此子树' : '移除此项')}
              </button>
            {/if}
          </div>
        {/if}
      </div>
    </fieldset>
  {:else}
    <p role="alert" class="error">无法识别此模板的结构，请刷新列表后重试。</p>
  {/if}

  {#if error}<p role="alert" class="error">{error}</p>{/if}
  <div class="editor-actions footer">
    <button class="btn" type="button" disabled={saving} onclick={onCancel}>返回模板列表</button>
    <button class="btn btn-primary" type="submit" disabled={saving || !definition}>
      {saving ? '正在保存…' : '保存模板'}
    </button>
  </div>
</form>

<style>
  .editor, fieldset, .node-picker, .node-fields, .field, .field-grid {
    display: grid;
    gap: var(--space-2);
    min-width: 0;
  }
  fieldset { margin: 0; padding: 0; border: 0; }
  .editor-layout { display: grid; grid-template-columns: minmax(145px, 1fr) minmax(0, 2fr); gap: var(--space-3); }
  .node-picker { align-content: start; }
  .node-list { display: grid; max-height: 230px; overflow: auto; align-content: start; }
  .node-option {
    display: flex;
    align-items: center;
    gap: var(--space-1);
    padding: var(--space-2) var(--space-1);
    padding-inline-start: calc(var(--space-1) + var(--space-2) * var(--template-level));
    border: 0;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text);
    text-align: left;
  }
  .node-option.selected { background: var(--color-primary-50); color: var(--color-primary); }
  .node-option span { min-width: 0; overflow-wrap: anywhere; }
  .node-fields { border-inline-start: 1px solid var(--color-border); padding-inline-start: var(--space-3); }
  .node-position { display: grid; grid-template-columns: minmax(0, 1fr) auto auto; gap: var(--space-2); align-items: end; }
  .field-grid { grid-template-columns: repeat(auto-fit, minmax(min(145px, 100%), 1fr)); }
  .field { color: var(--color-text-2); }
  input:not([type=checkbox]), textarea, select {
    padding: var(--space-1) var(--space-2);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font: inherit;
    min-width: 0;
  }
  .check, .tag-options, .editor-actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); }
  .remove { justify-self: start; }
  .remove, .error { color: var(--color-danger); }
  .footer { justify-content: flex-end; padding-top: var(--space-2); }
  @media (max-width: 560px) {
    .editor-layout { grid-template-columns: 1fr; }
    .node-fields { border: 0; padding-inline-start: 0; }
    .node-list { max-height: 140px; }
  }
</style>
