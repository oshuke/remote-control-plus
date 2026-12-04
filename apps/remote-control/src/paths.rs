//! Picking a writable folder when the preferred per-user locations are not
//! available (restricted tokens, stale ACLs, portable copies).

use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};

/// Returns the first candidate that can be created and written to.
///
/// A successful `create_dir_all` is not enough: an existing folder can still
/// deny writes. Every candidate gets a short write probe, so the caller either
/// gets a usable folder or an error listing every path that was tried.
pub fn writable_dir(candidates: &[PathBuf], what: &str) -> anyhow::Result<PathBuf> {
    let mut failures = Vec::new();
    for dir in candidates {
        match probe(dir) {
            Ok(()) => return Ok(dir.clone()),
            Err(error) => failures.push(format!("  {}: {error}", dir.display())),
        }
    }
    anyhow::bail!(
        "no writable folder for {what}; tried:\n{}",
        failures.join("\n")
    )
}

fn probe(dir: &Path) -> anyhow::Result<()> {
    fs::create_dir_all(dir)?;
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    let path = dir.join(format!(".rc-write-probe-{}-{nanos}", std::process::id()));
    let mut file = fs::OpenOptions::new().write(true).create_new(true).open(&path)?;
    file.write_all(b"probe")?;
    drop(file);
    let _ = fs::remove_file(&path);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn falls_back_to_the_next_writable_candidate() {
        let base = std::env::temp_dir().join(format!(
            "rc-paths-test-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_or(0, |d| d.as_nanos())
        ));
        fs::create_dir_all(&base).unwrap();
        let blocker = base.join("not-a-directory");
        fs::write(&blocker, b"x").unwrap();
        let unusable = blocker.join("child");
        let usable = base.join("usable");

        let chosen = writable_dir(&[unusable, usable.clone()], "test folder").unwrap();
        assert_eq!(chosen, usable);
        assert!(chosen.is_dir());

        let _ = fs::remove_dir_all(&base);
    }
}
