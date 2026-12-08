//! 本地任务召回：决定哪些任务值得放进提示词。
//!
//! 与 Android 的 `TaskRetriever` 保持同一套思路：中文按 bigram 切分（不引入分词库）、
//! 英文数字按词切分，按用户说法给任务打相关度分，只送相关的那些。
//!
//! 这样做的原因是 token：一条任务的快照约 260 字符，无脑塞 200 条要两万多 token，
//! 而用户实际只想改其中一两条。召回把上下文从「全量」压到「相关的那几条」。

use chrono::{DateTime, Local, TimeZone};
use serde_json::json;

use crate::TaskRef;

/// 召回条数的安全区间，与 Android 保持一致。
pub const MIN_RECALL: usize = 5;
pub const MAX_RECALL: usize = 200;
pub const DEFAULT_RECALL: usize = 20;

/// 没有任何关键词命中时的兜底：最近完成的条数，支持「改回未完成」。
const RECENT_DONE_LIMIT: usize = 10;

/// bigram 切出来的虚词。它们几乎能命中任何一句话，留着只会污染召回。
const STOP_WORDS: &[&str] = &[
    "帮我", "我的", "一下", "这个", "那个", "怎么", "可以", "麻烦", "今天", "明天",
    "后天", "本周", "这周", "下周", "现在", "然后", "还有", "以及", "所有", "全部",
    "一个", "一些", "什么", "为什", "么时", "时候", "任务", "事情", "一下", "改到",
    "调整", "修改", "改成", "记得", "需要", "想要", "准备", "安排", "计划", "规划",
];

/// 召回结果：被选中的任务 + 是否走了兜底。
#[derive(Debug, Clone, Default)]
pub struct RecalledTasks {
    pub tasks: Vec<TaskRef>,
    pub used_fallback: bool,
}

/// 把设置项里的召回条数换算成实际使用的上限。
///
/// 0 或负数表示「没配置 / 配置异常」，回落到推荐默认值而不是下限：
/// 用户没设过和设成 0 都不该变成「最省但最不准」的那一档。
/// 超过上限的值同样夹住，避免一个手误的配置把上下文撑爆。
pub fn effective_recall_limit(configured: i64) -> usize {
    if configured <= 0 {
        return DEFAULT_RECALL;
    }
    (configured as usize).clamp(MIN_RECALL, MAX_RECALL)
}

/// 按用户说法召回相关任务。
///
/// 原则：**相关就带上，只是按条数上限截断**，而不是取分数最高的固定 N 条——
/// 后者会让「把 A 和 B 都改到明天」这类批量说法漏掉 B。
pub fn recall_tasks(
    tasks: &[TaskRef],
    query: &str,
    now_ms: i64,
    limit: usize,
) -> RecalledTasks {
    let effective_limit = limit.clamp(MIN_RECALL, MAX_RECALL);
    let tokens = tokenize(query);

    let mut scored: Vec<(f64, &TaskRef)> = tasks
        .iter()
        .filter_map(|task| {
            // 只有真正命中关键词的任务才算「相关」；紧急程度只影响排序。
            let hit = relevance(task, &tokens);
            (hit > 0.0).then(|| (rank_score(task, &tokens, now_ms), task))
        })
        .collect();

    if !scored.is_empty() {
        // 分数高的在前；同分时截止早的在前，没有截止的按新→旧。
        scored.sort_by(|a, b| {
            b.0.partial_cmp(&a.0)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| due_key(a.1).cmp(&due_key(b.1)))
        });
        return RecalledTasks {
            tasks: scored
                .into_iter()
                .take(effective_limit)
                .map(|(_, task)| task.clone())
                .collect(),
            used_fallback: false,
        };
    }

    // 队列类说法（如「帮我规划今天」）没有关键词命中：给紧急任务 + 最近完成的。
    let mut picked: Vec<TaskRef> = tasks
        .iter()
        .filter(|task| task.status != "done")
        .filter(|task| task.priority == "high" || is_urgent(task, now_ms))
        .take(effective_limit)
        .cloned()
        .collect();
    let mut done: Vec<&TaskRef> = tasks.iter().filter(|task| task.status == "done").collect();
    done.sort_by(|a, b| due_key(b).cmp(&due_key(a)));
    picked.extend(done.into_iter().take(RECENT_DONE_LIMIT).cloned());
    picked.dedup_by(|a, b| a.id == b.id);

    RecalledTasks {
        tasks: picked,
        used_fallback: true,
    }
}

fn due_key(task: &TaskRef) -> i64 {
    task.due_at
        .as_deref()
        .and_then(parse_ms)
        .unwrap_or(i64::MAX)
}

fn parse_ms(raw: &str) -> Option<i64> {
    DateTime::parse_from_rfc3339(raw)
        .ok()
        .map(|value| value.timestamp_millis())
}

fn is_urgent(task: &TaskRef, now_ms: i64) -> bool {
    match task.due_at.as_deref().and_then(parse_ms) {
        Some(due) => due <= now_ms + 7 * 86_400_000,
        None => false,
    }
}

/// 中文 bigram + 英文/数字整词，去重后返回。
///
/// bigram 的代价是会把「帮我规划今天」切出「帮我」「规划」「今天」这类虚词，
/// 它们能命中一堆无关任务。因此这里滤掉常见虚词，只保留有区分度的片段。
pub fn tokenize(text: &str) -> Vec<String> {
    let normalized = text.to_lowercase();
    let mut tokens: Vec<String> = Vec::new();
    let mut push = |token: String| {
        if STOP_WORDS.contains(&token.as_str()) {
            return;
        }
        if !tokens.contains(&token) {
            tokens.push(token);
        }
    };

    // 英文 / 数字：连续至少 2 个字符作为一个词。
    let mut ascii_run = String::new();
    for ch in normalized.chars() {
        if ch.is_ascii_alphanumeric() {
            ascii_run.push(ch);
            continue;
        }
        if ascii_run.chars().count() >= 2 {
            push(ascii_run.clone());
        }
        ascii_run.clear();
    }
    if ascii_run.chars().count() >= 2 {
        push(ascii_run);
    }

    // 中文：连续片段按 2 字滑窗切分（不引分词库，但足以命中标题里的词）。
    let mut han_run: Vec<char> = Vec::new();
    let mut flush_han = |run: &mut Vec<char>| {
        if run.len() == 1 {
            push(run[0].to_string());
        } else if run.len() >= 2 {
            for index in 0..run.len() - 1 {
                push(format!("{}{}", run[index], run[index + 1]));
            }
        }
        run.clear();
    };
    for ch in normalized.chars() {
        if ('\u{4e00}'..='\u{9fa5}').contains(&ch) {
            han_run.push(ch);
        } else {
            flush_han(&mut han_run);
        }
    }
    flush_han(&mut han_run);

    tokens
}

/// 相关度打分。标题命中权重最高，其次是子任务。
///
/// 返回 0 表示「与用户说法无关」，调用方据此决定是否走兜底。
/// **紧急程度不计入这里**：那是排序信号，不是相关性——一旦掺进来，
/// 「帮我规划今天」这种没有具体任务名的说法会被误判成「有命中」，
/// 兜底分支永远不触发，上下文里就只剩几条紧急任务。
fn relevance(task: &TaskRef, tokens: &[String]) -> f64 {
    if tokens.is_empty() {
        return 0.0;
    }
    let title = task.title.to_lowercase();
    let subtasks = task
        .subtasks
        .iter()
        .map(|sub| sub.text.to_lowercase())
        .collect::<Vec<_>>()
        .join(" ");

    let mut score = 0.0;
    for token in tokens {
        if title.contains(token) {
            score += 3.0;
        } else if subtasks.contains(token) {
            score += 1.5;
        }
    }
    score
}

/// 排序用：相关度 + 紧急程度。
fn rank_score(task: &TaskRef, tokens: &[String], now_ms: i64) -> f64 {
    let mut score = relevance(task, tokens);
    if score > 0.0 && task.status != "done" && is_urgent(task, now_ms) {
        score += 0.6;
    }
    score
}

/// 召回结果的规模摘要，让模型知道总量而不必逐条读。
#[allow(dead_code)]
pub fn recall_summary(tasks: &[TaskRef], now_ms: i64) -> serde_json::Value {
    let open = tasks.iter().filter(|task| task.status != "done").count();
    let overdue = tasks
        .iter()
        .filter(|task| task.status != "done")
        .filter(|task| {
            task.due_at
                .as_deref()
                .and_then(parse_ms)
                .map(|due| due < now_ms)
                .unwrap_or(false)
        })
        .count();
    json!({
        "open_total": open,
        "overdue": overdue,
        "done_total": tasks.len() - open,
    })
}

/// 当前时间（毫秒），供调用方传进召回。
pub fn now_millis() -> i64 {
    Local::now().timestamp_millis()
}

/// 便于测试：把本地时间字符串转毫秒。
#[allow(dead_code)]
pub fn local_ms(year: i32, month: u32, day: u32) -> i64 {
    Local
        .with_ymd_and_hms(year, month, day, 0, 0, 0)
        .single()
        .map(|value| value.timestamp_millis())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::SubtaskRef;

    fn task(id: &str, title: &str) -> TaskRef {
        TaskRef {
            id: id.into(),
            title: title.into(),
            status: "todo".into(),
            priority: "mid".into(),
            list_id: "me-work".into(),
            start_at: None,
            due_at: None,
            remind_at: None,
            tag_ids: vec![],
            subtasks: vec![],
        }
    }

    #[test]
    fn tokenize_splits_chinese_bigrams_and_ascii_words() {
        let tokens = tokenize("写周报 report 2026");
        assert!(tokens.contains(&"写周".to_string()));
        assert!(tokens.contains(&"周报".to_string()));
        assert!(tokens.contains(&"report".to_string()));
        assert!(tokens.contains(&"2026".to_string()));
    }

    #[test]
    fn recalls_only_relevant_tasks() {
        // 用户只说「周报」，无关任务不该进上下文——这正是省 token 的来源。
        let tasks = vec![
            task("t-1", "写周报"),
            task("t-2", "买牛奶"),
            task("t-3", "健身"),
        ];
        let recalled = recall_tasks(&tasks, "把周报改到明天", now_millis(), DEFAULT_RECALL);

        assert!(!recalled.used_fallback);
        assert_eq!(recalled.tasks.len(), 1);
        assert_eq!(recalled.tasks[0].id, "t-1");
    }

    #[test]
    fn keeps_all_relevant_tasks_not_just_top_one() {
        // 批量说法必须能同时召回多条，否则「把 A 和 B 都改到明天」会漏掉 B。
        let tasks = vec![task("t-1", "写周报"), task("t-2", "周报配图")];
        let recalled = recall_tasks(&tasks, "把周报相关都改到明天", now_millis(), DEFAULT_RECALL);

        assert_eq!(recalled.tasks.len(), 2);
    }

    #[test]
    fn falls_back_to_urgent_when_no_keyword_matches() {
        // 「帮我规划今天」这类说法没有具体任务名，应给紧急任务而不是空上下文。
        let mut urgent = task("t-urgent", "交房租");
        urgent.due_at = Some("2026-01-01T09:00:00+08:00".into());
        let mut far = task("t-far", "明年的事");
        far.due_at = Some("2030-01-01T09:00:00+08:00".into());
        let tasks = vec![urgent, far];

        let recalled = recall_tasks(&tasks, "帮我规划今天", now_millis(), DEFAULT_RECALL);

        assert!(recalled.used_fallback);
        assert!(recalled.tasks.iter().any(|task| task.id == "t-urgent"));
    }

    #[test]
    fn respects_limit() {
        let tasks: Vec<TaskRef> = (0..50)
            .map(|index| task(&format!("t-{index}"), &format!("周报 {index}")))
            .collect();
        let recalled = recall_tasks(&tasks, "周报", now_millis(), 8);

        assert_eq!(recalled.tasks.len(), 8);
    }

    #[test]
    fn limit_is_clamped_to_safe_range() {
        let tasks: Vec<TaskRef> = (0..300)
            .map(|index| task(&format!("t-{index}"), &format!("周报 {index}")))
            .collect();

        // 传 0 不能被当成「不限量」，否则又回到塞全量。
        assert_eq!(recall_tasks(&tasks, "周报", now_millis(), 0).tasks.len(), MIN_RECALL);
        // 传超大值也不能突破上限，否则上下文会失控。
        assert_eq!(
            recall_tasks(&tasks, "周报", now_millis(), 9999).tasks.len(),
            MAX_RECALL
        );
    }

    #[test]
    fn effective_limit_falls_back_to_default_on_zero_or_negative() {
        // 没配置（0）与配置异常（负数）都回到推荐默认，而不是被夹到下限。
        assert_eq!(effective_recall_limit(0), DEFAULT_RECALL);
        assert_eq!(effective_recall_limit(-5), DEFAULT_RECALL);
    }

    #[test]
    fn effective_limit_keeps_valid_settings() {
        // 设置页给出的档位必须原样生效。
        for configured in [20i64, 50, 100, 200] {
            assert_eq!(effective_recall_limit(configured), configured as usize);
        }
    }

    #[test]
    fn effective_limit_clamps_out_of_range() {
        // 手误写个巨大的值不能把上下文撑爆。
        assert_eq!(effective_recall_limit(99_999), MAX_RECALL);
        assert_eq!(effective_recall_limit(1), MIN_RECALL);
    }

    #[test]
    fn matches_subtask_text() {
        let mut with_sub = task("t-1", "季度汇报");
        with_sub.subtasks = vec![SubtaskRef {
            id: "sub-1".into(),
            text: "汇总销售数据".into(),
            done: false,
        }];
        let tasks = vec![with_sub, task("t-2", "买牛奶")];

        let recalled = recall_tasks(&tasks, "销售数据要更新", now_millis(), DEFAULT_RECALL);

        assert_eq!(recalled.tasks.len(), 1);
        assert_eq!(recalled.tasks[0].id, "t-1");
    }
}
