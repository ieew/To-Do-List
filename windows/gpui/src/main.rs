//! 待办清单 Windows 桌面端（GPUI 版）。
//!
//! 第一阶段：复刻现有 Tauri 版主窗口的视觉骨架（标题栏 + 侧栏 + 清单页），
//! 数据先用内置演示数据，后续接入 `todo_windows_lib` 的投影与服务层。

use gpui_kit::component::button::{Button, ButtonVariants};
use gpui_kit::component::scroll::ScrollableElement;
use gpui_kit::*;

mod data;
mod theme;

use data::{SideItem, TaskView};

struct MainView {
    workspace: String,
    user: String,
    lists: Vec<SideItem>,
    tags: Vec<SideItem>,
    today: Vec<TaskView>,
    completed: Vec<TaskView>,
    open_count: usize,
    done_count: usize,
}

impl MainView {
    fn new() -> Self {
        match data::load() {
            Some(snapshot) => Self {
                workspace: snapshot.workspace,
                user: snapshot.user,
                lists: snapshot.lists,
                tags: snapshot.tags,
                today: snapshot.today,
                completed: snapshot.completed,
                open_count: snapshot.open_count,
                done_count: snapshot.done_count,
            },
            None => Self::demo(),
        }
    }

    fn demo() -> Self {
        Self {
            workspace: "我的空间".into(),
            user: "ieew".into(),
            lists: vec![
                SideItem { id: "today".into(), name: "今天".into(), color: 0x3B82F6, count: 1 },
                SideItem { id: "work".into(), name: "工作".into(), color: 0xF59E0B, count: 3 },
                SideItem { id: "life".into(), name: "生活".into(), color: 0x10B981, count: 2 },
                SideItem { id: "study".into(), name: "学习".into(), color: 0x8B5CF6, count: 0 },
            ],
            tags: vec![
                SideItem { id: "tag-important".into(), name: "重要".into(), color: 0xEF4444, count: 2 },
                SideItem { id: "tag-week".into(), name: "本周".into(), color: 0xF97316, count: 1 },
            ],
            today: vec![
                TaskView {
                    title: "给财务提供四张图纸的重量，具体参考微信聊天记录".into(),
                    meta: "工作 · #重要".into(),
                    done: false,
                    priority: 0xEF4444,
                },
                TaskView {
                    title: "调整待办清单的标签和清单分类设计".into(),
                    meta: "生活".into(),
                    done: false,
                    priority: 0xF59E0B,
                },
            ],
            completed: vec![TaskView {
                title: "梳理桌面端迁移到 GPUI 的分片计划".into(),
                meta: "工作".into(),
                done: true,
                priority: 0x64748B,
            }],
            open_count: 2,
            done_count: 1,
        }
    }
}

impl Render for MainView {
    fn render(&mut self, _window: &mut Window, _cx: &mut Context<Self>) -> impl IntoElement {
        let open = self.open_count;
        let done = self.done_count;
        let total = open + done;
        let percent = if total == 0 { 0.0 } else { done as f32 / total as f32 };

        div()
            .flex()
            .flex_col()
            .size_full()
            .bg(rgb(theme::BG))
            .text_size(px(theme::TEXT_BASE))
            .text_color(rgb(theme::TEXT))
            .child(self.title_bar())
            .child(
                div()
                    .flex()
                    .flex_row()
                    .flex_1()
                    .min_h(px(0.0))
                    .child(self.sidebar())
                    .child(self.content(open, done, total, percent)),
            )
    }
}

impl MainView {
    fn title_bar(&self) -> impl IntoElement {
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
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .justify_center()
                            .size(px(theme::SIZE_20))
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
                    .child(Button::new("quick-add").label("新建").primary())
                    .child(Button::new("sticky").label("便利贴").ghost())
                    .child(Button::new("settings").label("设置").ghost())
                    .child(
                        div()
                            .text_size(px(theme::TEXT_SM))
                            .text_color(rgb(theme::TEXT_3))
                            .child(self.user.clone()),
                    ),
            )
    }

    fn sidebar(&self) -> impl IntoElement {
        div()
            .flex()
            .flex_col()
            .w(px(theme::SIDEBAR_W))
            .h_full()
            .py(px(theme::SPACE_2))
            .bg(rgb(theme::SIDEBAR))
            .border_r_1()
            .border_color(rgb(theme::BORDER))
            .child(sidebar_section("清单"))
            .children(
                self.lists
                    .iter()
                    .enumerate()
                    .map(|(index, item)| sidebar_item("list", index, &item.name, item.color, item.count, index == 0)),
            )
            .child(sidebar_section("标签"))
            .children(
                self.tags
                    .iter()
                    .enumerate()
                    .map(|(index, item)| sidebar_item("tag", index, &item.name, item.color, item.count, false)),
            )
    }

    fn content(&self, open: usize, done: usize, total: usize, percent: f32) -> impl IntoElement {
        div()
            .flex()
            .flex_col()
            .flex_1()
            .h_full()
            .overflow_y_scrollbar()
            .child(
                div()
                    .flex()
                    .flex_col()
                    .gap(px(theme::SPACE_3))
                    .p(px(theme::SPACE_5))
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
                                            .text_size(px(theme::TEXT_XL))
                                            .font_weight(FontWeight::SEMIBOLD)
                                            .child("今天"),
                                    )
                                    .child(
                                        div()
                                            .text_size(px(theme::TEXT_SM))
                                            .text_color(rgb(theme::TEXT_3))
                                            .child(format!("{open} 项待办")),
                                    ),
                            )
                            .child(
                                div()
                                    .flex()
                                    .items_center()
                                    .gap(px(theme::SPACE_2))
                                    .child(Button::new("refresh").label("刷新").ghost())
                                    .child(Button::new("new-task").label("新建任务").primary()),
                            ),
                    )
                    .child(progress_card(done, total, percent))
                    .child(task_group("今天", &self.today))
                    .child(task_group("已完成", &self.completed)),
            )
    }
}

fn sidebar_section(title: &'static str) -> impl IntoElement {
    div()
        .px(px(theme::SPACE_3))
        .pt(px(theme::SPACE_2))
        .pb(px(theme::SPACE_1))
        .text_size(px(theme::TEXT_XS))
        .text_color(rgb(theme::TEXT_3))
        .child(title)
}

fn sidebar_item(
    kind: &'static str,
    index: usize,
    name: &str,
    color: u32,
    count: usize,
    active: bool,
) -> impl IntoElement {
    let base = div()
        .id(ElementId::Name(format!("{kind}-{index}").into()))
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

fn progress_card(done: usize, total: usize, percent: f32) -> impl IntoElement {
    let percent_text = (percent * 100.0).round() as i32;
    div()
        .flex()
        .flex_col()
        .gap(px(theme::SPACE_2))
        .p(px(theme::SPACE_3))
        .bg(rgb(theme::CARD))
        .rounded(px(theme::RADIUS_10))
        .border_1()
        .border_color(rgb(theme::BORDER))
        .child(
            div()
                .flex()
                .items_center()
                .justify_between()
                .child(div().text_size(px(theme::TEXT_BASE)).child("今日进度"))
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

fn task_group(title: &str, tasks: &[TaskView]) -> impl IntoElement {
    div()
        .flex()
        .flex_col()
        .gap(px(theme::SPACE_2))
        .child(
            div()
                .flex()
                .items_center()
                .justify_between()
                .text_size(px(theme::TEXT_SM))
                .text_color(rgb(theme::TEXT_3))
                .child(title.to_string())
                .child(format!("{} 项", tasks.len())),
        )
        .children(tasks.iter().map(task_card))
}

fn task_card(task: &TaskView) -> impl IntoElement {
    let mut checkbox = div()
        .flex()
        .items_center()
        .justify_center()
        .size(px(theme::SIZE_18))
        .rounded(px(theme::RADIUS_FULL))
        .border_1()
        .border_color(rgb(if task.done { theme::PRIMARY } else { theme::BORDER }))
        .text_size(px(theme::TEXT_XS))
        .text_color(rgb(0xFFFFFF))
        .child(if task.done { "✓" } else { "" });
    if task.done {
        checkbox = checkbox.bg(rgb(theme::PRIMARY));
    }

    let mut title = div()
        .text_size(px(theme::TEXT_BASE))
        .child(task.title.clone());
    if task.done {
        title = title.text_color(rgb(theme::TEXT_3));
    }

    div()
        .flex()
        .items_center()
        .gap(px(theme::SPACE_3))
        .px(px(theme::SPACE_3))
        .py(px(theme::SPACE_2))
        .bg(rgb(theme::CARD))
        .rounded(px(theme::RADIUS_10))
        .border_1()
        .border_color(rgb(theme::BORDER))
        .hover(|style| style.border_color(rgb(theme::PRIMARY_50)))
        .cursor_pointer()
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
                        .gap(px(theme::SPACE_2))
                        .text_size(px(theme::TEXT_SM))
                        .text_color(rgb(theme::TEXT_3))
                        .child(div().size(px(theme::SIZE_6)).rounded(px(theme::RADIUS_FULL)).bg(rgb(task.priority)))
                        .child(task.meta.clone()),
                ),
        )
}

fn apply_theme(cx: &mut App) {
    use gpui_kit::component::theme::Theme;

    let primary: Hsla = rgba(theme::PRIMARY).into();
    let primary_hover: Hsla = rgba(theme::PRIMARY_HOVER).into();
    let primary_active: Hsla = rgba(theme::PRIMARY_ACTIVE).into();
    let primary_50: Hsla = rgba(theme::PRIMARY_50).into();
    let white: Hsla = rgba(0xFFFFFF).into();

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
        theme.colors.background = rgba(theme::BG).into();
        theme.colors.foreground = rgba(theme::TEXT).into();
        theme.colors.border = rgba(theme::BORDER).into();
        theme.colors.sidebar = rgba(theme::SIDEBAR).into();
        theme.radius = px(theme::RADIUS_8);
        theme.radius_lg = px(theme::RADIUS_12);
        theme.font_size = px(theme::TEXT_BASE);
    });
}

fn main() {
    application().run(|cx| {
        init(cx);
        apply_theme(cx);
        open_window(
            WindowOptions {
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
