//! 待办清单 Windows 桌面端（GPUI 版）。
//!
//! 复刻现有 Tauri 版主窗口：标题栏 + 侧栏 + 清单页；数据来自真实 op_log 投影，
//! 勾选完成与切换清单通过 `todo_windows_lib::services` 写 op。

use gpui_kit::assets::IconName;
use gpui_kit::component::button::{Button, ButtonVariants};
use gpui_kit::component::input::{Input, InputState};
use gpui_kit::component::scroll::ScrollableElement;
use gpui_kit::component::Icon;
use gpui_kit::*;

// `on_click` 等交互方法来自 InteractiveElement，需显式引入。
use gpui_kit::InteractiveElement;

mod data;
mod theme;

use data::{SideItem, TaskView};

struct QuickAdd {
    title: Entity<InputState>,
    category_id: String,
    category_name: String,
}

/// 右侧详情抽屉：标题与备注用输入框，其余字段只读展示。
struct Detail {
    task_id: String,
    title: Entity<InputState>,
    notes: Entity<InputState>,
}

struct MainView {
    workspace: String,
    workspace_id: String,
    user: String,
    lists: Vec<SideItem>,
    tags: Vec<SideItem>,
    open: Vec<TaskView>,
    done: Vec<TaskView>,
    filter: String,
    quick_add: Option<QuickAdd>,
    detail: Option<Detail>,
}

impl MainView {
    fn new() -> Self {
        match data::load() {
            Some(snapshot) => Self::from_snapshot(snapshot),
            None => Self::demo(),
        }
    }

    fn from_snapshot(snapshot: data::Snapshot) -> Self {
        Self {
            workspace: snapshot.workspace,
            workspace_id: snapshot.workspace_id,
            user: snapshot.user,
            lists: snapshot.lists,
            tags: snapshot.tags,
            open: snapshot.open,
            done: snapshot.done,
            filter: "today".into(),
            quick_add: None,
            detail: None,
        }
    }

    fn demo() -> Self {
        Self {
            workspace: "我的空间".into(),
            workspace_id: "ws-demo".into(),
            user: "ieew".into(),
            lists: vec![
                SideItem { id: "today".into(), name: "今天".into(), color: 0x3B82F6, count: 1 },
                SideItem { id: "work".into(), name: "工作".into(), color: 0xF59E0B, count: 3 },
                SideItem { id: "life".into(), name: "生活".into(), color: 0x10B981, count: 2 },
                SideItem { id: "study".into(), name: "学习".into(), color: 0x8B5CF6, count: 0 },
                SideItem { id: "all".into(), name: "全部".into(), color: 0x64748B, count: 3 },
            ],
            tags: vec![
                SideItem { id: "tag-important".into(), name: "重要".into(), color: 0xEF4444, count: 2 },
                SideItem { id: "tag-week".into(), name: "本周".into(), color: 0xF97316, count: 1 },
            ],
            open: vec![
                TaskView {
                    id: "task-demo-1".into(),
                    title: "给财务提供四张图纸的重量，具体参考微信聊天记录".into(),
                    notes: String::new(),
                    meta: "工作 · #重要".into(),
                    priority_text: "中".into(),
                    due_label: "周六 15:02".into(),
                    category_ids: vec!["work".into()],
                    started: true,
                    done: false,
                    priority: 0xF59E0B,
                },
                TaskView {
                    id: "task-demo-2".into(),
                    title: "调整待办清单的标签和清单分类设计".into(),
                    notes: String::new(),
                    meta: "生活".into(),
                    priority_text: "中".into(),
                    due_label: "周六 17:49".into(),
                    category_ids: vec!["life".into()],
                    started: true,
                    done: false,
                    priority: 0xF59E0B,
                },
            ],
            done: vec![TaskView {
                id: "task-demo-3".into(),
                title: "梳理桌面端迁移到 GPUI 的分片计划".into(),
                notes: String::new(),
                meta: "工作".into(),
                priority_text: "中".into(),
                due_label: "周日 15:18".into(),
                category_ids: vec!["work".into()],
                started: true,
                done: true,
                priority: 0x64748B,
            }],
            filter: "today".into(),
            quick_add: None,
            detail: None,
        }
    }

    fn reload(&mut self) {
        if let Some(snapshot) = data::load() {
            let filter = self.filter.clone();
            *self = Self::from_snapshot(snapshot);
            self.filter = filter;
        }
    }

    fn toggle(&mut self, task_id: &str, done: bool, cx: &mut Context<Self>) {
        if data::set_done(&self.workspace_id, task_id, done) {
            self.reload();
            cx.notify();
        }
    }

    fn set_filter(&mut self, filter: String, cx: &mut Context<Self>) {
        self.filter = filter;
        cx.notify();
    }

    fn filter_title(&self) -> String {
        if self.filter == "today" {
            return "今天".into();
        }
        if self.filter == "all" {
            return "全部任务".into();
        }
        self.lists
            .iter()
            .find(|item| item.id == self.filter)
            .map(|item| item.name.clone())
            .unwrap_or_else(|| "今天".into())
    }

    /// 当前筛选下未完成的任务。
    fn visible(&self) -> Vec<TaskView> {
        match self.filter.as_str() {
            "today" => self.open.iter().filter(|task| task.started).cloned().collect(),
            "all" => self.open.clone(),
            id => self
                .open
                .iter()
                .filter(|task| task.category_ids.iter().any(|item| item == id))
                .cloned()
                .collect(),
        }
    }

    /// 今日进度：今天未完成 + 今天完成。
    fn today_progress(&self) -> (usize, usize) {
        let open = self.open.iter().filter(|task| task.started).count();
        (open, open + self.done.len())
    }

    /// 新建任务默认归属：当前清单优先，否则第一个非智能清单。
    fn default_category(&self) -> (String, String) {
        if self.filter != "today" && self.filter != "all" {
            if let Some(item) = self.lists.iter().find(|item| item.id == self.filter) {
                return (item.id.clone(), item.name.clone());
            }
        }
        self.lists
            .iter()
            .find(|item| item.id != "today" && item.id != "all")
            .map(|item| (item.id.clone(), item.name.clone()))
            .unwrap_or_else(|| (self.filter.clone(), "今天".into()))
    }

    fn open_quick_add(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        let (category_id, category_name) = self.default_category();
        let title = cx.new(|cx| InputState::new(window, cx).placeholder("要做什么？"));
        self.quick_add = Some(QuickAdd {
            title,
            category_id,
            category_name,
        });
        cx.notify();
    }

    fn submit_quick_add(&mut self, cx: &mut Context<Self>) {
        let Some(quick_add) = self.quick_add.take() else {
            return;
        };
        let title = quick_add.title.read(cx).value().to_string();
        let title = title.trim().to_string();
        if !title.is_empty() {
            data::create_task(&self.workspace_id, &title, &quick_add.category_id);
            self.reload();
        } else {
            self.quick_add = Some(quick_add);
        }
        cx.notify();
    }

    fn cancel_quick_add(&mut self, cx: &mut Context<Self>) {
        self.quick_add = None;
        cx.notify();
    }

    fn find_task(&self, task_id: &str) -> Option<&TaskView> {
        self.open
            .iter()
            .chain(self.done.iter())
            .find(|task| task.id == task_id)
    }

    fn open_detail(&mut self, task_id: String, window: &mut Window, cx: &mut Context<Self>) {
        let Some(task) = self.find_task(&task_id) else {
            return;
        };
        let title_value = task.title.clone();
        let notes_value = task.notes.clone();
        let title = cx.new(|cx| InputState::new(window, cx).default_value(title_value));
        let notes = cx.new(|cx| InputState::new(window, cx).default_value(notes_value));
        self.detail = Some(Detail {
            task_id,
            title,
            notes,
        });
        cx.notify();
    }

    fn close_detail(&mut self, cx: &mut Context<Self>) {
        self.detail = None;
        cx.notify();
    }

    fn save_detail(&mut self, cx: &mut Context<Self>) {
        let Some(detail) = self.detail.as_ref() else {
            return;
        };
        let title = detail.title.read(cx).value().to_string();
        let title = title.trim().to_string();
        if title.is_empty() {
            return;
        }
        let notes = detail.notes.read(cx).value().to_string();
        let task_id = detail.task_id.clone();
        let ok = data::set_title(&self.workspace_id, &task_id, &title)
            && data::set_notes(&self.workspace_id, &task_id, &notes);
        if ok {
            self.reload();
            self.detail = None;
        }
        cx.notify();
    }

    fn delete_detail(&mut self, cx: &mut Context<Self>) {
        let Some(detail) = self.detail.as_ref() else {
            return;
        };
        let task_id = detail.task_id.clone();
        if data::delete_task(&self.workspace_id, &task_id) {
            self.reload();
            self.detail = None;
        }
        cx.notify();
    }

    fn toggle_detail_done(&mut self, cx: &mut Context<Self>) {
        let Some(detail) = self.detail.as_ref() else {
            return;
        };
        let task_id = detail.task_id.clone();
        let next = self.find_task(&task_id).map(|task| !task.done).unwrap_or(true);
        if data::set_done(&self.workspace_id, &task_id, next) {
            self.reload();
        }
        cx.notify();
    }

    fn detail_panel(&self, detail: &Detail, cx: &mut Context<Self>) -> AnyElement {
        let task = self.find_task(&detail.task_id).cloned();
        let done = task.as_ref().map(|task| task.done).unwrap_or(false);
        let meta = task
            .as_ref()
            .map(|task| task.meta.clone())
            .unwrap_or_default();
        let priority = task
            .as_ref()
            .map(|task| task.priority)
            .unwrap_or(0xF59E0B);
        let priority_text = match priority {
            0xEF4444 => "高",
            0x3B82F6 => "低",
            _ => "中",
        };
        div()
            .absolute()
            .top(px(theme::TITLEBAR_H))
            .right(px(0.0))
            .bottom(px(0.0))
            .w(px(theme::DRAWER_W))
            .flex()
            .flex_col()
            .gap(px(theme::SPACE_3))
            .p(px(theme::SPACE_4))
            .bg(rgb(theme::CARD))
            .border_l_1()
            .border_color(rgb(theme::BORDER))
            .child(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .child(
                        div()
                            .text_size(px(theme::TEXT_MD))
                            .font_weight(FontWeight::SEMIBOLD)
                            .child("任务详情"),
                    )
                    .child(
                        div()
                            .id(ElementId::Name("detail-close".into()))
                            .cursor_pointer()
                            .text_size(px(theme::TEXT_SM))
                            .text_color(rgb(theme::TEXT_3))
                            .hover(|style| style.text_color(rgb(theme::TEXT)))
                            .child("关闭")
                            .on_click(cx.listener(|this, _: &ClickEvent, _: &mut Window, cx| {
                                this.close_detail(cx);
                            })),
                    ),
            )
            .child(
                div()
                    .text_size(px(theme::TEXT_XS))
                    .text_color(rgb(theme::TEXT_3))
                    .child("标题"),
            )
            .child(
                Input::new(&detail.title)
                    .w_full()
                    .bg(rgb(theme::CARD))
                    .text_color(rgb(theme::TEXT)),
            )
            .child(
                div()
                    .text_size(px(theme::TEXT_XS))
                    .text_color(rgb(theme::TEXT_3))
                    .child("分类与标签"),
            )
            .child(
                div()
                    .text_size(px(theme::TEXT_SM))
                    .text_color(rgb(theme::TEXT_2))
                    .child(if meta.is_empty() {
                        "未设置".to_string()
                    } else {
                        meta
                    }),
            )
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap(px(theme::SPACE_2))
                    .child(
                        div()
                            .text_size(px(theme::TEXT_XS))
                            .text_color(rgb(theme::TEXT_3))
                            .child("优先级"),
                    )
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap(px(theme::SPACE_1))
                            .child(
                                div()
                                    .size(px(theme::SIZE_8))
                                    .rounded(px(theme::RADIUS_FULL))
                                    .bg(rgb(priority)),
                            )
                            .child(
                                div()
                                    .text_size(px(theme::TEXT_SM))
                                    .text_color(rgb(theme::TEXT_2))
                                    .child(priority_text.to_string()),
                            ),
                    ),
            )
            .child(
                div()
                    .text_size(px(theme::TEXT_XS))
                    .text_color(rgb(theme::TEXT_3))
                    .child("备注"),
            )
            .child(
                Input::new(&detail.notes)
                    .w_full()
                    .bg(rgb(theme::CARD))
                    .text_color(rgb(theme::TEXT)),
            )
            .child(div().flex_1())
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap(px(theme::SPACE_2))
                    .child(
                        Button::new("detail-done")
                            .label(if done { "恢复未完成" } else { "标记完成" })
                            .ghost()
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.toggle_detail_done(cx);
                            })),
                    )
                    .child(div().flex_1())
                    .child(
                        Button::new("detail-delete")
                            .label("删除")
                            .ghost()
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.delete_detail(cx);
                            })),
                    )
                    .child(
                        Button::new("detail-save")
                            .label("保存")
                            .primary()
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.save_detail(cx);
                            })),
                    ),
            )
            .into_any_element()
    }

    fn quick_add_overlay(&self, quick_add: &QuickAdd, cx: &mut Context<Self>) -> AnyElement {
        div()
            .absolute()
            .top(px(0.0))
            .left(px(0.0))
            .size_full()
            .flex()
            .items_center()
            .justify_center()
            .bg(rgba(0x0F172A66))
            .child(
                div()
                    .w(px(440.0))
                    .flex()
                    .flex_col()
                    .gap(px(theme::SPACE_3))
                    .p(px(theme::SPACE_4))
                    .bg(rgb(theme::CARD))
                    .rounded(px(theme::RADIUS_12))
                    .border_1()
                    .border_color(rgb(theme::BORDER))
                    .child(
                        div()
                            .text_size(px(theme::TEXT_LG))
                            .font_weight(FontWeight::SEMIBOLD)
                            .child("新建任务"),
                    )
                    .child(
                        Input::new(&quick_add.title)
                            .w_full()
                            .bg(rgb(theme::CARD))
                            .text_color(rgb(theme::TEXT)),
                    )
                    .child(
                        div()
                            .text_size(px(theme::TEXT_SM))
                            .text_color(rgb(theme::TEXT_3))
                            .child(format!("分类：{}", quick_add.category_name)),
                    )
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .justify_end()
                            .gap(px(theme::SPACE_2))
                            .child(
                                Button::new("qa-cancel")
                                    .label("取消")
                                    .ghost()
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.cancel_quick_add(cx);
                                    })),
                            )
                            .child(
                                Button::new("qa-submit")
                                    .label("创建任务")
                                    .primary()
                                    .on_click(cx.listener(|this, _, _, cx| {
                                        this.submit_quick_add(cx);
                                    })),
                            ),
                    ),
            )
            .into_any_element()
    }
}

impl Render for MainView {
    fn render(&mut self, _window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let (open, total) = self.today_progress();
        let done = total - open;
        let percent = if total == 0 { 0.0 } else { done as f32 / total as f32 };
        let title = self.filter_title();
        let tasks = self.visible();
        let done_tasks = self.done.clone();
        let overlay = self
            .quick_add
            .as_ref()
            .map(|quick_add| self.quick_add_overlay(quick_add, cx));
        let detail_panel = self
            .detail
            .as_ref()
            .map(|detail| self.detail_panel(detail, cx));

        let mut root = div()
            .flex()
            .flex_col()
            .size_full()
            .bg(rgb(0xF1F5F9))
            .rounded(px(theme::RADIUS_12))
            .overflow_hidden()
            .text_size(px(theme::TEXT_BASE))
            .text_color(rgb(theme::TEXT))
            .child(self.title_bar(cx))
            .child(
                div()
                    .flex()
                    .flex_row()
                    .flex_1()
                    .min_h(px(0.0))
                    .child(self.sidebar(cx))
                    .child(self.content(cx, &title, &tasks, &done_tasks, open, total, percent)),
            );
        if let Some(overlay) = overlay {
            root = root.child(overlay);
        }
        if let Some(panel) = detail_panel {
            root = root.child(panel);
        }
        root
    }
}

impl MainView {
    fn title_bar(&self, cx: &mut Context<Self>) -> Div {
        div()
            .flex()
            .items_center()
            .justify_between()
            .h(px(theme::TITLEBAR_H))
            .px(px(theme::SPACE_3))
            .bg(rgb(theme::CARD))
            .border_b_1()
            .border_color(rgb(theme::BORDER))
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap(px(theme::SPACE_2))
                    .window_control_area(WindowControlArea::Drag)
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .justify_center()
                            .size(px(theme::SIZE_22))
                            .rounded(px(theme::RADIUS_6))
                            .bg(rgb(theme::PRIMARY))
                            .text_color(rgb(0xFFFFFF))
                            .text_size(px(theme::TEXT_XS))
                            .child("✓"),
                    )
                    .child(
                        div()
                            .text_size(px(theme::TEXT_MD))
                            .font_weight(FontWeight::SEMIBOLD)
                            .child("待办清单"),
                    )
                    .child(
                        div()
                            .text_size(px(theme::TEXT_SM))
                            .text_color(rgb(theme::TEXT_3))
                            .child(self.workspace.clone()),
                    ),
            )
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap(px(theme::SPACE_2))
                    .child(header_button("sticky", Some("便利贴"), None))
                    .child(header_button(
                        "new-sticky",
                        Some("新便利贴"),
                        Some(IconName::Plus),
                    ))
                    .child(header_button("settings", None, Some(IconName::Settings)))
                    .child(
                        div()
                            .w(px(1.0))
                            .h(px(16.0))
                            .mx(px(theme::SPACE_1))
                            .bg(rgb(theme::BORDER)),
                    )
                    .child(window_control(
                        "win-min",
                        WindowControlArea::Min,
                        "—",
                        false,
                    ))
                    .child(window_control(
                        "win-max",
                        WindowControlArea::Max,
                        "▢",
                        false,
                    ))
                    .child(window_control("win-close", WindowControlArea::Close, "×", true)),
            )
    }

    fn sidebar(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let active = self.filter.clone();
        let mut children: Vec<AnyElement> = Vec::new();
        children.push(
            div()
                .flex()
                .items_center()
                .gap(px(theme::SPACE_2))
                .mx(px(theme::SPACE_2))
                .mb(px(theme::SPACE_2))
                .px(px(theme::SPACE_2))
                .h(px(theme::SIZE_34))
                .rounded(px(theme::RADIUS_8))
                .bg(rgb(theme::CARD))
                .border_1()
                .border_color(rgb(theme::BORDER))
                .child(
                    div()
                        .flex()
                        .items_center()
                        .justify_center()
                        .size(px(theme::SIZE_22))
                        .rounded(px(theme::RADIUS_6))
                        .bg(rgb(theme::PRIMARY))
                        .text_color(rgb(0xFFFFFF))
                        .text_size(px(theme::TEXT_XS))
                        .child("我"),
                )
                .child(
                    div()
                        .flex_1()
                        .text_size(px(theme::TEXT_MD))
                        .child(self.workspace.clone()),
                )
                .child(
                    div()
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child("⌄"),
                )
                .into_any_element(),
        );
        children.push(sidebar_section("清单").into_any_element());
        for (index, item) in self.lists.iter().enumerate() {
            let filter = item.id.clone();
            let is_active = item.id == active;
            children.push(
                sidebar_item(
                    ElementId::Name(format!("list-{index}").into()),
                    &item.name,
                    item.color,
                    item.count,
                    is_active,
                )
                .on_click(cx.listener(move |this, _: &ClickEvent, _: &mut Window, cx| {
                    this.set_filter(filter.clone(), cx);
                }))
                .into_any_element(),
            );
        }
        children.push(sidebar_section("标签").into_any_element());
        for (index, item) in self.tags.iter().enumerate() {
            let filter = item.id.clone();
            children.push(
                sidebar_item(
                    ElementId::Name(format!("tag-{index}").into()),
                    &item.name,
                    item.color,
                    item.count,
                    false,
                )
                .on_click(cx.listener(move |this, _: &ClickEvent, _: &mut Window, cx| {
                    this.set_filter(filter.clone(), cx);
                }))
                .into_any_element(),
            );
        }

        children.push(
            div()
                .flex()
                .items_center()
                .gap(px(theme::SPACE_2))
                .mx(px(theme::SPACE_2))
                .mt(px(theme::SPACE_2))
                .px(px(theme::SPACE_2))
                .h(px(theme::SIZE_30))
                .rounded(px(theme::RADIUS_6))
                .cursor_pointer()
                .hover(|style| style.bg(rgb(theme::HOVER)))
                .child(
                    div()
                        .text_size(px(theme::TEXT_BASE))
                        .text_color(rgb(theme::TEXT_2))
                        .child("↻"),
                )
                .child(div().flex_1().text_size(px(theme::TEXT_BASE)).child("历史"))
                .child(
                    div()
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child("全部"),
                )
                .into_any_element(),
        );
        children.push(div().flex_1().into_any_element());
        children.push(
            div()
                .flex()
                .flex_col()
                .gap(px(theme::SPACE_1))
                .mx(px(theme::SPACE_2))
                .mb(px(theme::SPACE_2))
                .px(px(theme::SPACE_2))
                .py(px(theme::SPACE_2))
                .child(
                    div()
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child("成员 · 1"),
                )
                .child(
                    div()
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child("还没有其他协作成员"),
                )
                .child(
                    div()
                        .mt(px(theme::SPACE_1))
                        .px(px(theme::SPACE_2))
                        .py(px(2.0))
                        .rounded(px(theme::RADIUS_6))
                        .border_1()
                        .border_color(rgb(theme::PRIMARY_50))
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::PRIMARY))
                        .cursor_pointer()
                        .child("邀请成员"),
                )
                .into_any_element(),
        );
        children.push(
            div()
                .flex()
                .items_center()
                .gap(px(theme::SPACE_2))
                .mx(px(theme::SPACE_2))
                .mb(px(theme::SPACE_2))
                .px(px(theme::SPACE_2))
                .h(px(theme::SIZE_34))
                .rounded(px(theme::RADIUS_8))
                .bg(rgb(0xEEF2FF))
                .child(
                    div()
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(0x6366F1))
                        .child("✦ AI 助手"),
                )
                .child(div().flex_1())
                .child(
                    div()
                        .text_size(px(theme::TEXT_XS))
                        .text_color(rgb(0x6366F1))
                        .child("本地运行"),
                )
                .into_any_element(),
        );

        div()
            .flex()
            .flex_col()
            .w(px(theme::SIDEBAR_W))
            .h_full()
            .py(px(theme::SPACE_2))
            .bg(rgb(theme::SIDEBAR))
            .border_r_1()
            .border_color(rgb(theme::BORDER))
            .children(children)
    }

    fn content(
        &self,
        cx: &mut Context<Self>,
        title: &str,
        tasks: &[TaskView],
        done_tasks: &[TaskView],
        open: usize,
        total: usize,
        percent: f32,
    ) -> impl IntoElement {
        let mut task_cards: Vec<AnyElement> = Vec::new();
        for task in tasks {
            task_cards.push(task_card(task, cx).into_any_element());
        }
        let mut done_cards: Vec<AnyElement> = Vec::new();
        for task in done_tasks {
            done_cards.push(task_card(task, cx).into_any_element());
        }
        let done_group = if done_cards.is_empty() {
            div()
        } else {
            task_group("已完成", done_cards)
        };

        div()
            .flex()
            .flex_col()
            .flex_1()
            .h_full()
            .bg(rgb(0xFFFFFF))
            .overflow_y_scrollbar()
            .child(
                div()
                    .flex()
                    .flex_col()
                    .gap(px(theme::SPACE_3))
                    .px(px(theme::SPACE_6))
                    .pt(px(theme::SPACE_4))
                    .pb(px(theme::SPACE_5))
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap(px(theme::SPACE_2))
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap(px(theme::SPACE_2))
                                    .flex_1()
                                    .h(px(29.0))
                                    .px(px(theme::SPACE_3))
                                    .rounded(px(theme::RADIUS_6))
                                    .border_1()
                                    .border_color(rgb(theme::BORDER))
                                    .bg(rgb(0xF1F5F9))
                                    .child(
                                        Icon::new(IconName::Search)
                                            .size(px(14.0))
                                            .text_color(rgb(theme::TEXT_3)),
                                    )
                                    .child(
                                        div()
                                            .text_size(px(theme::TEXT_BASE))
                                            .text_color(rgb(theme::TEXT_3))
                                            .child("搜索任务…"),
                                    )
                                    .child(div().flex_1())
                                    .child(
                                        div()
                                            .px(px(5.0))
                                            .py(px(1.0))
                                            .rounded(px(4.0))
                                            .border_1()
                                            .border_color(rgb(theme::BORDER))
                                            .text_size(px(theme::TEXT_XS))
                                            .text_color(rgb(theme::TEXT_3))
                                            .child("Ctrl F"),
                                    ),
                            )
                            .child(
                                Button::new("new-task")
                                    .label("＋ 新建")
                                    .primary()
                                    .h(px(29.0))
                                    .px(px(12.0))
                                    .rounded(px(theme::RADIUS_6))
                                    .text_size(px(theme::TEXT_BASE))
                                    .on_click(cx.listener(|this, _, window, cx| {
                                        this.open_quick_add(window, cx);
                                    })),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap(px(2.0))
                                    .p(px(2.0))
                                    .rounded(px(theme::RADIUS_8))
                                    .bg(rgb(0xF1F5F9))
                                    .child(view_tab(
                                        "view-today",
                                        "今天",
                                        self.filter != "all",
                                        Some("today"),
                                        cx,
                                    ))
                                    .child(view_tab("view-calendar", "日历", false, None, cx))
                                    .child(view_tab("view-stats", "统计", false, None, cx)),
                            ),
                    )
                    .child(progress_card(total - open, total, percent))
                    .child(task_group(
                        if tasks.is_empty() { "今天" } else { title },
                        task_cards,
                    ))
                    .child(add_task_row(cx))
                    .child(done_group),
            )
    }
}

fn window_control(
    id: &'static str,
    area: WindowControlArea,
    label: &'static str,
    danger: bool,
) -> impl IntoElement {
    let (hover_bg, hover_fg) = if danger {
        (rgb(0xE81123), rgb(0xFFFFFF))
    } else {
        (rgb(theme::HOVER), rgb(theme::TEXT))
    };
    div()
        .id(ElementId::Name(id.into()))
        .flex()
        .items_center()
        .justify_center()
        .w(px(46.0))
        .h(px(theme::TITLEBAR_H))
        .text_size(px(theme::TEXT_SM))
        .text_color(rgb(theme::TEXT_2))
        .cursor_pointer()
        .window_control_area(area)
        .hover(move |style| style.bg(hover_bg).text_color(hover_fg))
        .child(label)
}

fn sidebar_section(title: &'static str) -> Div {
    div()
        .px(px(theme::SPACE_3))
        .pt(px(theme::SPACE_2))
        .pb(px(theme::SPACE_1))
        .text_size(px(theme::TEXT_XS))
        .text_color(rgb(theme::TEXT_3))
        .child(title)
}

fn sidebar_item(
    id: ElementId,
    name: &str,
    color: u32,
    count: usize,
    active: bool,
) -> Stateful<Div> {
    let base = div()
        .id(id)
        .flex()
        .items_center()
        .gap(px(theme::SPACE_2))
        .h(px(theme::SIZE_30))
        .mx(px(theme::SPACE_2))
        .px(px(theme::SPACE_2))
        .rounded(px(theme::RADIUS_6))
        .text_size(px(theme::TEXT_BASE))
        .cursor_pointer()
        .child(div().size(px(theme::SIZE_8)).rounded(px(theme::RADIUS_FULL)).bg(rgb(color)))
        .child(div().flex_1().child(name.to_string()))
        .child(
            div()
                .text_size(px(theme::TEXT_SM))
                .text_color(rgb(theme::TEXT_3))
                .child(count.to_string()),
        );

    if active {
        base.bg(rgb(theme::CARD)).border_1().border_color(rgb(theme::BORDER))
    } else {
        base.hover(|style| style.bg(rgb(theme::HOVER)))
    }
}

fn progress_card(done: usize, total: usize, percent: f32) -> Div {
    let percent_text = (percent * 100.0).round() as i32;
    div()
        .flex()
        .flex_col()
        .gap(px(theme::SPACE_2))
        .p(px(theme::SPACE_3))
        .bg(linear_gradient(
            90.0,
            linear_color_stop(rgb(0xEFF6FF), 0.0),
            linear_color_stop(rgb(0xF0FDF4), 1.0),
        ))
        .rounded(px(theme::RADIUS_10))
        .border_1()
        .border_color(rgb(0xE2E8F0))
        .child(
            div()
                .flex()
                .items_center()
                .justify_between()
                .child(
                    div()
                        .flex()
                        .items_center()
                        .gap(px(theme::SPACE_2))
                        .child(
                            div()
                                .text_size(px(theme::TEXT_MD))
                                .font_weight(FontWeight::SEMIBOLD)
                                .text_color(rgb(theme::TEXT))
                                .child("今日进度"),
                        )
                        .child(
                            div()
                                .px(px(7.0))
                                .py(px(2.0))
                                .rounded(px(theme::RADIUS_FULL))
                                .bg(rgba(0xFFFFFFB3))
                                .text_size(px(theme::TEXT_XS))
                                .text_color(rgb(theme::TEXT_2))
                                .child("今天"),
                        ),
                )
                .child(
                    div()
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child(format!("{done} / {total} 完成 · {percent_text}%")),
                ),
        )
        .child(
            div()
                .h(px(theme::SIZE_6))
                .w_full()
                .rounded(px(theme::RADIUS_FULL))
                .bg(rgb(theme::BORDER_2))
                .child(
                    div()
                        .h_full()
                        .w(relative(percent))
                        .rounded(px(theme::RADIUS_FULL))
                        .bg(rgb(theme::SUCCESS)),
                ),
        )
}

fn task_group(title: &str, cards: Vec<AnyElement>) -> Div {
    div()
        .flex()
        .flex_col()
        .gap(px(theme::SPACE_2))
        .child(
            div()
                .flex()
                .items_center()
                .gap(px(theme::SPACE_1))
                .text_size(px(theme::TEXT_SM))
                .text_color(rgb(theme::TEXT_3))
                .child("⌄")
                .child(title.to_string())
                .child(format!("{}项待办", cards.len())),
        )
        .children(cards)
}

/// 顶部视图切换的分段按钮（今天/日历/统计）。
/// 标题栏右侧的普通按钮（便利贴 / 新便利贴 / 设置）。
fn header_button(
    id: &'static str,
    label: Option<&'static str>,
    icon: Option<IconName>,
) -> Stateful<Div> {
    let mut base = div()
        .id(ElementId::Name(id.into()))
        .flex()
        .flex_shrink_0()
        .items_center()
        .justify_center()
        .gap(px(3.0))
        .h(px(24.0))
        .px(px(9.0))
        .rounded(px(theme::RADIUS_6))
        .border_1()
        .border_color(rgb(theme::BORDER))
        .bg(rgb(theme::CARD))
        .text_size(px(theme::TEXT_XS))
        .text_color(rgb(theme::TEXT_2))
        .cursor_pointer()
        .hover(|style| style.bg(rgb(theme::HOVER)).text_color(rgb(theme::TEXT)));
    if let Some(icon) = icon {
        base = base.child(Icon::new(icon).size(px(13.0)).flex_shrink_0());
    }
    if let Some(label) = label {
        base = base.child(label);
    }
    base
}

fn view_tab(
    id: &'static str,
    label: &'static str,
    active: bool,
    filter: Option<&'static str>,
    cx: &mut Context<MainView>,
) -> Stateful<Div> {
    let base = div()
        .id(ElementId::Name(id.into()))
        .flex()
        .items_center()
        .justify_center()
        .h(px(26.0))
        .px(px(theme::SPACE_3))
        .rounded(px(theme::RADIUS_6))
        .text_size(px(theme::TEXT_BASE))
        .cursor_pointer()
        .child(label);
    let base = if active {
        base.bg(rgb(theme::CARD))
            .text_color(rgb(theme::TEXT))
            .shadow_sm()
    } else {
        base.text_color(rgb(theme::TEXT_2))
            .hover(|style| style.text_color(rgb(theme::TEXT)))
    };
    match filter {
        Some(filter) => base.on_click(cx.listener(move |this, _: &ClickEvent, _: &mut Window, cx| {
            this.set_filter(filter.to_string(), cx);
        })),
        None => base,
    }
}

/// 列表中「添加一个新待办…」行。
fn add_task_row(cx: &mut Context<MainView>) -> Stateful<Div> {
    div()
        .id(ElementId::Name("add-task".into()))
        .flex()
        .items_center()
        .gap(px(theme::SPACE_2))
        .h(px(theme::SIZE_34))
        .px(px(theme::SPACE_3))
        .rounded(px(theme::RADIUS_6))
        .border_1()
        .border_color(rgb(theme::BORDER_2))
        .text_size(px(theme::TEXT_BASE))
        .text_color(rgb(theme::TEXT_3))
        .cursor_pointer()
        .hover(|style| style.bg(rgb(theme::HOVER)).border_color(rgb(theme::BORDER)))
        .child("＋")
        .child("添加一个新待办…")
        .on_click(cx.listener(|this, _, window, cx| {
            this.open_quick_add(window, cx);
        }))
}

fn task_card(task: &TaskView, cx: &mut Context<MainView>) -> Stateful<Div> {
    let mut checkbox = div()
        .id(ElementId::Name(format!("check-{}", task.id).into()))
        .flex()
        .items_center()
        .justify_center()
        .size(px(theme::SIZE_18))
        .rounded(px(theme::RADIUS_FULL))
        .border_1()
        .border_color(rgb(if task.done { theme::PRIMARY } else { theme::BORDER }))
        .text_size(px(theme::TEXT_XS))
        .text_color(rgb(0xFFFFFF))
        .cursor_pointer()
        .child(if task.done { "✓" } else { "" });
    if task.done {
        checkbox = checkbox.bg(rgb(theme::PRIMARY));
    }

    let task_id = task.id.clone();
    let done = task.done;
    let checkbox = checkbox.on_click(cx.listener(move |this, _: &ClickEvent, _: &mut Window, cx| {
        cx.stop_propagation();
        this.toggle(&task_id, !done, cx);
    }));

    let mut title = div()
        .text_size(px(theme::TEXT_MD))
        .child(task.title.clone());
    if task.done {
        title = title.text_color(rgb(theme::TEXT_3));
    }

    let meta_text = if task.due_label.is_empty() {
        task.priority_text.clone()
    } else {
        format!("{} {}", task.priority_text, task.due_label)
    };

    let open_id = task.id.clone();
    div()
        .id(ElementId::Name(format!("task-{}", task.id).into()))
        .flex()
        .items_center()
        .gap(px(theme::SPACE_3))
        .px(px(theme::SPACE_2))
        .py(px(theme::SPACE_2))
        .rounded(px(theme::RADIUS_6))
        .hover(|style| style.bg(rgb(theme::HOVER)))
        .cursor_pointer()
        .on_click(cx.listener(move |this, _: &ClickEvent, window, cx| {
            this.open_detail(open_id.clone(), window, cx);
        }))
        .child(checkbox)
        .child(
            div()
                .flex()
                .flex_col()
                .gap(px(theme::SPACE_1))
                .flex_1()
                .child(title)
                .child(
                    div()
                        .flex()
                        .items_center()
                        .gap(px(theme::SPACE_1))
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child(
                            div()
                                .size(px(theme::SIZE_6))
                                .rounded(px(theme::RADIUS_FULL))
                                .bg(rgb(task.priority)),
                        )
                        .child(meta_text),
                ),
        )
}

fn apply_theme(cx: &mut App) {
    use gpui_kit::component::theme::Theme;

    let primary: Hsla = rgb(theme::PRIMARY).into();
    let primary_hover: Hsla = rgb(theme::PRIMARY_HOVER).into();
    let primary_active: Hsla = rgb(theme::PRIMARY_ACTIVE).into();
    let primary_50: Hsla = rgb(theme::PRIMARY_50).into();
    let white: Hsla = rgb(0xFFFFFF).into();

    Theme::update(cx, |theme| {
        theme.colors.primary = primary;
        theme.colors.primary_foreground = white;
        theme.colors.ring = primary;
        theme.colors.accent = primary_50;
        theme.colors.accent_foreground = primary;
        theme.colors.button_primary = primary;
        theme.colors.button_primary_hover = primary_hover;
        theme.colors.button_primary_active = primary_active;
        theme.colors.button_primary_foreground = white;
        theme.colors.background = rgb(theme::BG).into();
        theme.colors.foreground = rgb(theme::TEXT).into();
        theme.colors.border = rgb(theme::BORDER).into();
        theme.colors.sidebar = rgb(theme::SIDEBAR).into();
        theme.colors.secondary = white;
        theme.colors.secondary_hover = rgb(theme::HOVER).into();
        theme.colors.secondary_active = rgb(0xF1F5F9).into();
        theme.colors.secondary_foreground = rgb(theme::TEXT).into();
        theme.colors.button_secondary = white;
        theme.colors.button_secondary_hover = rgb(theme::HOVER).into();
        theme.colors.button_secondary_active = rgb(0xF1F5F9).into();
        theme.colors.button_secondary_foreground = rgb(theme::TEXT).into();
        theme.colors.muted = rgb(theme::HOVER).into();
        theme.colors.muted_foreground = rgb(theme::TEXT_2).into();
        theme.radius = px(theme::RADIUS_8);
        theme.radius_lg = px(theme::RADIUS_12);
        theme.font_size = px(theme::TEXT_BASE);
    });
}

fn main() {
    application()
        .with_assets(gpui_kit::assets::Assets)
        .run(|cx| {
        init(cx);
        apply_theme(cx);
        open_window(
            WindowOptions {
                titlebar: Some(TitlebarOptions {
                    title: Some("待办清单".into()),
                    appears_transparent: true,
                    traffic_light_position: None,
                }),
                window_decorations: Some(WindowDecorations::Client),
                window_background: WindowBackgroundAppearance::Transparent,
                window_bounds: Some(WindowBounds::Windowed(Bounds::new(
                    point(px(80.0), px(80.0)),
                    size(px(1120.0), px(760.0)),
                ))),
                ..Default::default()
            },
            cx,
            |_window, cx| cx.new(|_| MainView::new()),
        )
        .expect("无法创建主窗口");
    });
}
