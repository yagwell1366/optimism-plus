//! Frame streamed UTF-16 for Piper. Never cut a surrogate pair or split a
//! number at a decimal point. Keep a partial sentence until more text arrives.
pub const LIMIT: usize = 180;

fn boundary(s: &[u16], flush: bool) -> usize {
    let mut word = 0;
    for (i, &c) in s.iter().enumerate() {
        if matches!(c, 9 | 10 | 13 | 32) {
            word = i + 1;
            if i > 0
                && (matches!(s[i - 1], 33 | 46 | 63)
                    || c == 10
                    || (i >= 60 && matches!(s[i - 1], 44 | 58 | 59)))
            {
                return word;
            }
        }
    }
    if s.len() == LIMIT {
        if word > LIMIT / 2 {
            return word;
        }
        if matches!(s.last(), Some(0xd800..=0xdbff)) {
            return LIMIT - 1;
        }
        return LIMIT;
    }
    if flush {
        s.len()
    } else {
        0
    }
}

// Compact markup in place. The caller retains any unconsumed suffix.
pub fn phrase(s: &mut [u16], flush: bool) -> (usize, usize) {
    let end = boundary(s, flush);
    let mut written = 0;
    for i in 0..end {
        let c = s[i];
        if !matches!(c, 42 | 95 | 35 | 96 | 62) {
            s[written] = c;
            written += 1;
        }
    }
    (end, written)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn split(text: &str, flush: bool) -> (String, String) {
        let mut buf: Vec<_> = text.encode_utf16().collect();
        let (end, n) = phrase(&mut buf, flush);
        (
            String::from_utf16(&buf[..n]).unwrap(),
            String::from_utf16(&buf[end..]).unwrap(),
        )
    }
    #[test]
    fn streams_without_waiting_for_end() {
        let (first, tail) = split("**First** 3.14! Second", false);
        assert_eq!(first, "First 3.14! ");
        assert_eq!(tail, "Second");
        assert_eq!(split(&tail, false).0, "");
        assert_eq!(split(&tail, true).0, "Second");
    }
    #[test]
    fn hard_limit_keeps_surrogates_intact() {
        let mut s = [97; LIMIT];
        s[LIMIT - 1] = 0xd83d;
        assert_eq!(phrase(&mut s, false), (LIMIT - 1, LIMIT - 1));
    }
}
