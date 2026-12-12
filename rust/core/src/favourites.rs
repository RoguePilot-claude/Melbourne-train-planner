//! Saved trips: just the two station names, kept as plain text (one "From<TAB>To" per
//! line, the same as the Kotlin app) so they plan on any day's timetable. Newest first.

use crate::timetable::normalise_name;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Favourite {
    pub from: String,
    pub to: String,
}

impl Favourite {
    pub fn new(from: &str, to: &str) -> Self {
        Favourite { from: from.trim().to_string(), to: to.trim().to_string() }
    }
    pub fn title(&self) -> String {
        format!("{} → {}", self.from, self.to)
    }
    fn same(&self, o: &Favourite) -> bool {
        normalise_name(&self.from) == normalise_name(&o.from) && normalise_name(&self.to) == normalise_name(&o.to)
    }
}

pub fn decode(text: &str) -> Vec<Favourite> {
    let mut out: Vec<Favourite> = Vec::new();
    for line in text.lines() {
        let parts: Vec<&str> = line.split('\t').collect();
        if let [a, b] = parts[..] {
            let f = Favourite::new(a, b);
            if !f.from.is_empty() && !f.to.is_empty() && !out.contains(&f) {
                out.push(f);
            }
        }
    }
    out
}

pub fn encode(list: &[Favourite]) -> String {
    let clean = |s: &str| s.replace(['\t', '\n'], " ").trim().to_string();
    list.iter().map(|f| format!("{}\t{}", clean(&f.from), clean(&f.to))).collect::<Vec<_>>().join("\n")
}

/// Puts `f` at the top, removing an older copy of it.
pub fn add(list: &[Favourite], f: Favourite) -> Vec<Favourite> {
    let mut out = vec![f.clone()];
    out.extend(list.iter().filter(|x| !x.same(&f)).cloned());
    out
}

pub fn remove(list: &[Favourite], f: &Favourite) -> Vec<Favourite> {
    list.iter().filter(|x| !x.same(f)).cloned().collect()
}

pub fn contains(list: &[Favourite], from: &str, to: &str) -> bool {
    let f = Favourite::new(from, to);
    !f.from.is_empty() && !f.to.is_empty() && list.iter().any(|x| x.same(&f))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_newest_first_no_repeats() {
        let mut list = add(&[], Favourite::new("Westall", "Upfield"));
        list = add(&list, Favourite::new("Upfield", "Westall"));
        list = add(&list, Favourite::new("westall station", "UPFIELD"));
        assert_eq!(list, vec![Favourite::new("westall station", "UPFIELD"), Favourite::new("Upfield", "Westall")]);
        assert_eq!(decode(&encode(&list)), list);
        assert!(contains(&list, "Westall", "Upfield"));
        assert_eq!(remove(&list, &Favourite::new("Westall", "Upfield")), vec![Favourite::new("Upfield", "Westall")]);
        assert!(decode("junk\n\t\n").is_empty());
        // The Kotlin app writes the same text.
        assert_eq!(encode(&[Favourite::new("Westall", "Upfield")]), "Westall\tUpfield");
    }
}
