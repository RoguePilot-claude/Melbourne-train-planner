//! The last few stations planned from or to, offered as soon as a station box is tapped.

/// Stations remembered.
pub const KEEP: usize = 6;

/// `names` put at the front of `list`, newest first, without repeats, at most [KEEP].
pub fn push(list: &[String], names: &[&str]) -> Vec<String> {
    let mut out: Vec<String> = Vec::with_capacity(KEEP);
    for n in names.iter().map(|n| n.trim()).chain(list.iter().map(|n| n.trim())) {
        if !n.is_empty() && !out.iter().any(|o| o.eq_ignore_ascii_case(n)) {
            out.push(n.to_string());
        }
    }
    out.truncate(KEEP);
    out
}

/// One name a line.
pub fn encode(list: &[String]) -> String {
    list.iter().map(|n| format!("{n}\n")).collect()
}

pub fn decode(text: &str) -> Vec<String> {
    push(&[], &text.lines().collect::<Vec<_>>())
}

/// What to suggest in a box that holds `typed`: the remembered stations other than the one
/// already in the box.
pub fn suggestions(list: &[String], typed: &str) -> Vec<String> {
    list.iter().filter(|n| !n.eq_ignore_ascii_case(typed.trim())).cloned().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn newest_first_without_repeats() {
        let list = push(&[], &["Westall", "Upfield"]);
        assert_eq!(list, vec!["Westall", "Upfield"]);
        let list = push(&list, &["Flinders Street", "westall"]);
        assert_eq!(list, vec!["Flinders Street", "westall", "Upfield"]);
        let many: Vec<String> = (0..10).map(|i| format!("S{i}")).collect();
        assert_eq!(push(&many, &["A"]).len(), KEEP);
        assert_eq!(decode(&encode(&list)), list);
        assert_eq!(suggestions(&list, " Upfield "), vec!["Flinders Street", "westall"]);
    }
}
