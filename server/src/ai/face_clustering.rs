//! Face → person clustering (N8, TODO §4g).
//!
//! Replaced the single-link `clustering::cluster_faces` for faces; pets use
//! this algorithm too since O3 (`pet_pipeline`). Parameters were chosen offline against the 11,610 live ArcFace
//! embeddings (TODO §4g N8a table): biggest person 1,554 faces at 48% impurity
//! → 445 at 0%, conflicts 348 → 65, at −7% coverage.
//!
//! The rules, in order:
//! 1. A face may LINK (start or bridge a person) only if it is **linkable**:
//!    its long bbox edge is ≥ [`FaceParams::min_link_px`] and it has at least
//!    one neighbour at ≥ [`FaceParams::link`]. Tiny/blurred faces have noisy
//!    embeddings and were the chain that fused distinct people.
//! 2. Linkable pairs are unioned strongest-first, refused when
//!    - the two groups' centroids disagree (< `link`) — centroid-linkage guard;
//!    - the groups hold two DISSIMILAR (< [`FaceParams::cannot_link_below`])
//!      faces of the same photo — two people in one photo are two people.
//!      ("Soft": a duplicate detection / collage copy of the same face, ≥ 0.5,
//!      does not block — plain any-shared-photo cannot-link measured far worse);
//!    - both groups are anchored to DIFFERENT existing people (see below).
//! 3. A centroid merge pass at ≥ [`FaceParams::merge`] under the same refusals
//!    joins halves of one person that no single pair bridged.
//! 4. Every non-linkable face joins the person of its most similar linkable
//!    neighbour (≥ `link`), else stays alone.
//!
//! **Anchors** make the same algorithm the incremental one: a face with
//! `anchor = Some(person_id)` already belongs to that DB person. Anchored faces
//! are seeded together, never move, and two anchored people are never merged —
//! so labels, manual merges/splits/assignments survive every pass (the old
//! remap folded people into each other and undid corrections). New faces may
//! join an anchored person or form new ones. With no anchors this is the full
//! re-cluster the admin repair runs.

use std::collections::HashMap;

/// Tuning. `Default` is the measured N8a choice.
#[derive(Debug, Clone, Copy)]
pub struct FaceParams {
    /// Cosine similarity at which two faces are neighbours / may link.
    pub link: f32,
    /// Minimum long bbox edge, in source-photo pixels, for a face to link.
    pub min_link_px: f32,
    /// Two faces of one photo below this similarity are different people.
    pub cannot_link_below: f32,
    /// Centroid similarity for the merge pass; `0.0` disables the pass.
    pub merge: f32,
}

impl Default for FaceParams {
    fn default() -> Self {
        Self {
            link: 0.46,
            min_link_px: 48.0,
            cannot_link_below: 0.5,
            merge: 0.5,
        }
    }
}

/// One face to place.
#[derive(Debug, Clone)]
pub struct FaceInput {
    pub embedding: Vec<f32>,
    /// Any per-photo key; faces with equal keys share a photo.
    pub photo: usize,
    /// Long bbox edge in source pixels; `0.0` when unknown (never links).
    pub px: f32,
    /// The DB person this face already belongs to, if any.
    pub anchor: Option<i64>,
}

/// Where a face ends up.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Person {
    /// An existing DB person (the face's own anchor, or one a new face joined).
    Existing(i64),
    /// A new person; indexes are dense from 0 in first-face order.
    New(usize),
}

/// Counters for the pass log line.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct FaceStats {
    pub faces: usize,
    /// Faces without a usable embedding (wrong length / zero norm): never linked.
    pub inert: usize,
    pub linkable: usize,
    pub neighbour_pairs: usize,
    pub links: usize,
    pub merged_by_pass: usize,
    pub refused_guard: usize,
    pub refused_cannot_link: usize,
    pub refused_anchor: usize,
    pub joined_neighbour: usize,
    pub new_people: usize,
}

#[derive(Debug)]
pub struct FaceOutcome {
    /// One entry per input face, same order.
    pub people: Vec<Person>,
    pub stats: FaceStats,
}

/// Place every face into a person. Pure and deterministic.
pub fn cluster_people(faces: &[FaceInput], p: &FaceParams) -> FaceOutcome {
    let n = faces.len();
    let mut stats = FaceStats {
        faces: n,
        ..FaceStats::default()
    };
    if n == 0 {
        return FaceOutcome {
            people: vec![],
            stats,
        };
    }

    // Unit vectors; only the dominant dimensionality takes part (a legacy
    // 128-d histogram embedding is not comparable with 512-d ArcFace).
    let dim = dominant_dim(faces);
    let unit: Vec<Option<Vec<f32>>> = faces
        .iter()
        .map(|f| {
            (f.embedding.len() == dim)
                .then(|| normalise(&f.embedding))
                .flatten()
        })
        .collect();
    stats.inert = unit.iter().filter(|u| u.is_none()).count();

    let neighbours = neighbour_lists(&unit, faces, p.link);
    stats.neighbour_pairs = neighbours.iter().map(Vec::len).sum::<usize>() / 2;

    let linkable: Vec<bool> = (0..n)
        .map(|i| {
            unit[i].is_some()
                && faces[i].px >= p.min_link_px
                // An anchored face already has a person; the pair that would
                // reach it is itself the neighbour the rule asks for.
                && (faces[i].anchor.is_some() || !neighbours[i].is_empty())
        })
        .collect();
    stats.linkable = linkable.iter().filter(|&&l| l).count();

    let mut g = Groups::new(&unit, faces);

    // Seed anchored faces into their existing people.
    let mut first_of_anchor: HashMap<i64, usize> = HashMap::new();
    for i in 0..n {
        if let (Some(a), Some(_)) = (faces[i].anchor, &unit[i]) {
            match first_of_anchor.get(&a) {
                Some(&f) => g.union(f, i),
                None => {
                    first_of_anchor.insert(a, i);
                }
            }
        }
    }

    // Link phase: linkable pairs, strongest first.
    let mut pairs: Vec<(f32, usize, usize)> = Vec::new();
    for (i, list) in neighbours.iter().enumerate() {
        if !linkable[i] {
            continue;
        }
        for &(j, s) in list {
            if j > i && linkable[j] {
                pairs.push((s, i, j));
            }
        }
    }
    sort_desc(&mut pairs);
    for &(_, i, j) in &pairs {
        let (a, b) = (g.find(i), g.find(j));
        if a == b {
            continue;
        }
        match g.refusal(a, b, p.link, p.cannot_link_below) {
            Some(Refusal::Anchor) => stats.refused_anchor += 1,
            Some(Refusal::CannotLink) => stats.refused_cannot_link += 1,
            Some(Refusal::Guard) => stats.refused_guard += 1,
            None => {
                g.union(a, b);
                stats.links += 1;
            }
        }
    }

    // Merge pass: rejoin halves of one person.
    if p.merge > 0.0 {
        loop {
            let mut roots: Vec<usize> = (0..n)
                .filter(|&i| linkable[i] || (faces[i].anchor.is_some() && unit[i].is_some()))
                .map(|i| g.find(i))
                .collect();
            roots.sort_unstable();
            roots.dedup();
            roots.retain(|&r| g.photo_count(r) >= 2);
            let cents: Vec<Vec<f32>> = roots
                .iter()
                .map(|&r| normalise_or_zero(&g.sum[r]))
                .collect();
            let mut cand: Vec<(f32, usize, usize)> = Vec::new();
            for x in 0..roots.len() {
                for y in (x + 1)..roots.len() {
                    let s = dot(&cents[x], &cents[y]);
                    if s >= p.merge {
                        cand.push((s, roots[x], roots[y]));
                    }
                }
            }
            sort_desc(&mut cand);
            let mut done = 0;
            for &(_, x, y) in &cand {
                let (a, b) = (g.find(x), g.find(y));
                if a == b {
                    continue;
                }
                if g.refusal(a, b, p.merge, p.cannot_link_below).is_none() {
                    g.union(a, b);
                    done += 1;
                }
            }
            stats.merged_by_pass += done;
            if done == 0 {
                break;
            }
        }
    }

    // Non-linkable, unanchored faces join their best linkable neighbour.
    let mut root_of: Vec<usize> = (0..n).map(|i| g.find(i)).collect();
    for i in 0..n {
        if linkable[i] || faces[i].anchor.is_some() {
            continue;
        }
        let best = neighbours[i].iter().filter(|(j, _)| linkable[*j]).fold(
            None::<(usize, f32)>,
            |acc, &(j, s)| match acc {
                Some((_, bs)) if bs >= s => acc,
                _ => Some((j, s)),
            },
        );
        if let Some((j, _)) = best {
            root_of[i] = g.find(j);
            stats.joined_neighbour += 1;
        }
    }

    // Name the groups.
    let mut new_index: HashMap<usize, usize> = HashMap::new();
    let people: Vec<Person> = (0..n)
        .map(|i| {
            if let Some(a) = faces[i].anchor {
                return Person::Existing(a);
            }
            let r = root_of[i];
            match g.anchor[r] {
                Some(a) => Person::Existing(a),
                None => {
                    let next = new_index.len();
                    Person::New(*new_index.entry(r).or_insert(next))
                }
            }
        })
        .collect();
    stats.new_people = new_index.len();

    FaceOutcome { people, stats }
}

enum Refusal {
    Anchor,
    CannotLink,
    Guard,
}

/// Union-find over faces carrying, per root: embedding sum (centroid), the
/// anchored person, and the faces per photo (for cannot-link).
struct Groups<'a> {
    parent: Vec<usize>,
    sum: Vec<Vec<f32>>,
    anchor: Vec<Option<i64>>,
    by_photo: Vec<HashMap<usize, Vec<usize>>>,
    unit: &'a [Option<Vec<f32>>],
}

impl<'a> Groups<'a> {
    fn new(unit: &'a [Option<Vec<f32>>], faces: &[FaceInput]) -> Self {
        let n = faces.len();
        Self {
            parent: (0..n).collect(),
            sum: unit.iter().map(|u| u.clone().unwrap_or_default()).collect(),
            anchor: faces.iter().map(|f| f.anchor).collect(),
            by_photo: faces
                .iter()
                .enumerate()
                .map(|(i, f)| HashMap::from([(f.photo, vec![i])]))
                .collect(),
            unit,
        }
    }

    fn find(&mut self, x: usize) -> usize {
        let mut r = x;
        while self.parent[r] != r {
            r = self.parent[r];
        }
        let mut c = x;
        while self.parent[c] != r {
            let next = self.parent[c];
            self.parent[c] = r;
            c = next;
        }
        r
    }

    fn photo_count(&self, root: usize) -> usize {
        self.by_photo[root].len()
    }

    /// Why roots `a` and `b` must not merge at centroid threshold `guard`.
    fn refusal(&self, a: usize, b: usize, guard: f32, cannot_below: f32) -> Option<Refusal> {
        if let (Some(x), Some(y)) = (self.anchor[a], self.anchor[b]) {
            if x != y {
                return Some(Refusal::Anchor);
            }
        }
        if self.conflict(a, b, cannot_below) {
            return Some(Refusal::CannotLink);
        }
        let (sa, sb) = (&self.sum[a], &self.sum[b]);
        if cosine(sa, sb) < guard {
            return Some(Refusal::Guard);
        }
        None
    }

    fn conflict(&self, a: usize, b: usize, below: f32) -> bool {
        let (small, other) = if self.by_photo[a].len() <= self.by_photo[b].len() {
            (&self.by_photo[a], &self.by_photo[b])
        } else {
            (&self.by_photo[b], &self.by_photo[a])
        };
        for (photo, xs) in small {
            if let Some(ys) = other.get(photo) {
                for &x in xs {
                    for &y in ys {
                        if let (Some(ux), Some(uy)) = (&self.unit[x], &self.unit[y]) {
                            if dot(ux, uy) < below {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        false
    }

    /// Join `b`'s root under `a`'s root (lower index wins, for determinism).
    fn union(&mut self, a: usize, b: usize) {
        let (ra, rb) = (self.find(a), self.find(b));
        if ra == rb {
            return;
        }
        let (target, source) = (ra.min(rb), ra.max(rb));
        let src_sum = std::mem::take(&mut self.sum[source]);
        if self.sum[target].len() == src_sum.len() {
            for (t, s) in self.sum[target].iter_mut().zip(&src_sum) {
                *t += s;
            }
        } else if self.sum[target].is_empty() {
            self.sum[target] = src_sum;
        }
        self.anchor[target] = self.anchor[target].or(self.anchor[source]);
        for (photo, fs) in std::mem::take(&mut self.by_photo[source]) {
            self.by_photo[target].entry(photo).or_default().extend(fs);
        }
        self.parent[source] = target;
    }
}

/// For every face, its neighbours at similarity ≥ `link`. Pairs where BOTH
/// faces are anchored are skipped: they can never change anything (same
/// person already, or a merge the anchor rule refuses), and skipping them makes
/// an incremental pass O(new × all) instead of O(all²).
fn neighbour_lists(
    unit: &[Option<Vec<f32>>],
    faces: &[FaceInput],
    link: f32,
) -> Vec<Vec<(usize, f32)>> {
    let n = unit.len();
    let threads = std::thread::available_parallelism()
        .map(|t| t.get())
        .unwrap_or(1)
        .clamp(1, 8)
        .min(n.max(1));
    // Rows are interleaved across threads: row i costs n-i, so striding
    // balances the triangle.
    let found: Vec<Vec<(usize, usize, f32)>> = std::thread::scope(|s| {
        let handles: Vec<_> = (0..threads)
            .map(|t| {
                s.spawn(move || {
                    let mut out = Vec::new();
                    let mut i = t;
                    while i < n {
                        if let Some(ui) = &unit[i] {
                            for j in (i + 1)..n {
                                if faces[i].anchor.is_some() && faces[j].anchor.is_some() {
                                    continue;
                                }
                                if let Some(uj) = &unit[j] {
                                    let sim = dot(ui, uj);
                                    if sim >= link {
                                        out.push((i, j, sim));
                                    }
                                }
                            }
                        }
                        i += threads;
                    }
                    out
                })
            })
            .collect();
        handles
            .into_iter()
            .map(|h| h.join().unwrap_or_default())
            .collect()
    });
    let mut lists = vec![Vec::new(); n];
    for chunk in found {
        for (i, j, s) in chunk {
            lists[i].push((j, s));
            lists[j].push((i, s));
        }
    }
    lists
}

fn dominant_dim(faces: &[FaceInput]) -> usize {
    let mut counts: HashMap<usize, usize> = HashMap::new();
    for f in faces {
        if !f.embedding.is_empty() {
            *counts.entry(f.embedding.len()).or_default() += 1;
        }
    }
    // Ties → larger dimension (ArcFace over a legacy histogram).
    counts
        .into_iter()
        .max_by_key(|&(d, c)| (c, d))
        .map(|(d, _)| d)
        .unwrap_or(0)
}

fn normalise(v: &[f32]) -> Option<Vec<f32>> {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    (norm > 1e-6 && norm.is_finite()).then(|| v.iter().map(|x| x / norm).collect())
}

fn normalise_or_zero(v: &[f32]) -> Vec<f32> {
    normalise(v).unwrap_or_else(|| vec![0.0; v.len()])
}

fn dot(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

fn cosine(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() {
        return 0.0;
    }
    match (normalise(a), normalise(b)) {
        (Some(x), Some(y)) => dot(&x, &y),
        _ => 0.0,
    }
}

fn sort_desc(v: &mut [(f32, usize, usize)]) {
    // Ties broken by index so the result never depends on thread scheduling.
    v.sort_by(|a, b| {
        b.0.partial_cmp(&a.0)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then(a.1.cmp(&b.1))
            .then(a.2.cmp(&b.2))
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    const D: usize = 64;

    /// `k` exactly orthonormal vectors in D dims (Gram-Schmidt over an LCG), so
    /// every similarity in these tests is exact rather than "about".
    fn basis(k: usize) -> Vec<Vec<f32>> {
        let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
        let mut out: Vec<Vec<f32>> = Vec::new();
        while out.len() < k {
            let mut v: Vec<f64> = (0..D)
                .map(|_| {
                    state = state
                        .wrapping_mul(6364136223846793005)
                        .wrapping_add(1442695040888963407);
                    ((state >> 11) as f64 / (1u64 << 53) as f64) - 0.5
                })
                .collect();
            for b in &out {
                let d: f64 = v.iter().zip(b).map(|(x, y)| x * *y as f64).sum();
                for (x, y) in v.iter_mut().zip(b) {
                    *x -= d * *y as f64;
                }
            }
            let norm = v.iter().map(|x| x * x).sum::<f64>().sqrt();
            out.push(v.iter().map(|x| (x / norm) as f32).collect());
        }
        out
    }

    /// Σ wᵢ·eᵢ (the e's are orthonormal, so cos between two such combos is
    /// their weight dot product over the norms).
    fn combo(parts: &[(f32, &Vec<f32>)]) -> Vec<f32> {
        let mut v = vec![0.0f32; D];
        for (w, e) in parts {
            for (x, y) in v.iter_mut().zip(e.iter()) {
                *x += w * y;
            }
        }
        v
    }

    fn face(embedding: Vec<f32>, photo: usize, px: f32) -> FaceInput {
        FaceInput {
            embedding,
            photo,
            px,
            anchor: None,
        }
    }

    fn run(faces: &[FaceInput]) -> Vec<Person> {
        cluster_people(faces, &FaceParams::default()).people
    }

    /// `n` faces of one person on base `e`: 0.8·e + 0.6·noise ⇒ pairwise 0.64.
    fn person(e: &Vec<f32>, noise: &[Vec<f32>], photo0: usize, px: f32) -> Vec<FaceInput> {
        noise
            .iter()
            .enumerate()
            .map(|(k, nz)| face(combo(&[(0.8, e), (0.6, nz)]), photo0 + k, px))
            .collect()
    }

    #[test]
    fn empty_input_places_nothing() {
        let out = cluster_people(&[], &FaceParams::default());
        assert!(out.people.is_empty());
    }

    #[test]
    fn two_people_stay_two_people() {
        let b = basis(12);
        let mut faces = person(&b[0], &b[2..7], 0, 120.0);
        faces.extend(person(&b[1], &b[7..12], 100, 120.0));
        let got = run(&faces);
        assert!(got[..5].iter().all(|p| *p == got[0]), "P split: {got:?}");
        assert!(got[5..].iter().all(|p| *p == got[5]), "Q split: {got:?}");
        assert_ne!(got[0], got[5], "P and Q merged");
    }

    /// The N8 merge bug: a run of tiny faces drifting from P to Q, each very
    /// like the next. They may not link, so they cannot carry P into Q.
    #[test]
    fn small_faces_cannot_chain_two_people_together() {
        let b = basis(12);
        let mut faces = person(&b[0], &b[2..7], 0, 120.0);
        faces.extend(person(&b[1], &b[7..12], 100, 120.0));
        for (k, deg) in (5..=85).step_by(5).enumerate() {
            let t = (deg as f32).to_radians();
            faces.push(face(
                combo(&[(t.cos(), &b[0]), (t.sin(), &b[1])]),
                200 + k,
                30.0,
            ));
        }
        let got = run(&faces);
        assert_ne!(got[0], got[5], "small bridge faces fused P and Q: {got:?}");

        // The px gate is what holds: let the same faces link and the chain
        // drags P and Q together.
        let lax = FaceParams {
            min_link_px: 0.0,
            ..FaceParams::default()
        };
        let lax_got = cluster_people(&faces, &lax).people;
        assert_eq!(
            lax_got[0], lax_got[5],
            "control: without the px gate the chain should merge"
        );
    }

    #[test]
    fn small_faces_join_their_best_linkable_neighbour_but_never_pair_up() {
        let b = basis(12);
        let mut faces = person(&b[0], &b[2..7], 0, 120.0);
        // A small face of P (0.8 to P's base ⇒ 0.64 to each P face).
        faces.push(face(combo(&[(0.8, &b[0]), (0.6, &b[7])]), 50, 30.0));
        // Two near-identical small faces of nobody we know.
        faces.push(face(combo(&[(0.95, &b[1]), (0.31, &b[8])]), 60, 30.0));
        faces.push(face(combo(&[(0.95, &b[1]), (0.31, &b[9])]), 61, 30.0));
        let got = run(&faces);
        assert_eq!(got[5], got[0], "small P face should join P");
        assert_ne!(got[6], got[7], "two small faces linked each other");
    }

    /// Two people who look alike (0.48) never become one person when they
    /// stand in the same photo — and DO merge without that photo, so the
    /// cannot-link is what separates them.
    #[test]
    fn two_faces_of_one_photo_are_two_people() {
        let b = basis(4);
        let c = 0.48f32;
        let p_vec = b[0].clone();
        let q_vec = combo(&[(c, &b[0]), ((1.0 - c * c).sqrt(), &b[1])]);
        let build = |shared: bool| {
            vec![
                face(p_vec.clone(), 0, 120.0),
                face(q_vec.clone(), if shared { 0 } else { 1 }, 120.0),
            ]
        };
        let apart = run(&build(true));
        assert_ne!(apart[0], apart[1], "same-photo look-alikes merged");
        let together = run(&build(false));
        assert_eq!(
            together[0], together[1],
            "control: without a shared photo they link"
        );
    }

    #[test]
    fn duplicate_detection_in_one_photo_does_not_block() {
        let b = basis(8);
        let mut faces = person(&b[0], &b[2..6], 0, 120.0);
        // A second detection of face 0 in its own photo (collage copy, 0.9).
        faces.push(face(
            combo(&[(0.8, &b[0]), (0.55, &b[2]), (0.24, &b[6])]),
            0,
            120.0,
        ));
        let got = run(&faces);
        assert!(
            got.iter().all(|p| *p == got[0]),
            "duplicate split the person: {got:?}"
        );
    }

    /// One person photographed in two styles: inside a style 0.70, across 0.45
    /// (no pair links), centroids 0.60. The merge pass must rejoin them.
    #[test]
    fn halves_of_one_person_rejoin_in_the_merge_pass() {
        let b = basis(16);
        let (al, be, ga) = (0.45f32.sqrt(), 0.25f32.sqrt(), 0.30f32.sqrt());
        let mut faces = Vec::new();
        for k in 0..6 {
            faces.push(face(
                combo(&[(al, &b[0]), (be, &b[1]), (ga, &b[3 + k])]),
                k,
                120.0,
            ));
        }
        for k in 0..6 {
            faces.push(face(
                combo(&[(al, &b[0]), (be, &b[2]), (ga, &b[9 + k])]),
                10 + k,
                120.0,
            ));
        }
        let got = run(&faces);
        assert!(
            got.iter().all(|p| *p == got[0]),
            "halves not rejoined: {got:?}"
        );

        let no_pass = FaceParams {
            merge: 0.0,
            ..FaceParams::default()
        };
        let split = cluster_people(&faces, &no_pass).people;
        assert_ne!(
            split[0], split[6],
            "control: without the pass the halves stay apart"
        );
    }

    // ── anchors: the incremental pass ──────────────────────────────────

    fn anchored(mut f: FaceInput, a: i64) -> FaceInput {
        f.anchor = Some(a);
        f
    }

    #[test]
    fn anchored_faces_never_move_and_people_never_merge() {
        let b = basis(12);
        // X and Y are the SAME look (would be one person in a full pass) but
        // the owner keeps them apart (manual split).
        let mut faces: Vec<FaceInput> = person(&b[0], &b[2..5], 0, 120.0)
            .into_iter()
            .map(|f| anchored(f, 10))
            .collect();
        faces.extend(
            person(&b[0], &b[5..8], 10, 120.0)
                .into_iter()
                .map(|f| anchored(f, 20)),
        );
        // A face the owner manually assigned to X although it looks nothing like X.
        faces.push(anchored(face(b[1].clone(), 30, 120.0), 10));
        // A new face like both.
        faces.push(face(b[0].clone(), 40, 120.0));

        let got = run(&faces);
        for (i, f) in faces.iter().enumerate() {
            if let Some(a) = f.anchor {
                assert_eq!(got[i], Person::Existing(a), "anchored face {i} moved");
            }
        }
        assert!(
            matches!(got[7], Person::Existing(10) | Person::Existing(20)),
            "new face should join an existing person: {:?}",
            got[7]
        );
    }

    #[test]
    fn new_faces_form_new_people_or_join_existing_ones() {
        let b = basis(16);
        let mut faces: Vec<FaceInput> = person(&b[0], &b[2..5], 0, 120.0)
            .into_iter()
            .map(|f| anchored(f, 7))
            .collect();
        faces.extend(person(&b[0], &b[5..7], 10, 120.0)); // new, P
        faces.extend(person(&b[1], &b[7..10], 20, 120.0)); // new, a stranger
        let got = run(&faces);
        assert_eq!(got[3], Person::Existing(7));
        assert_eq!(got[4], Person::Existing(7));
        assert_eq!(got[5], Person::New(0));
        assert!(got[5..8].iter().all(|p| *p == Person::New(0)), "{got:?}");
    }

    #[test]
    fn faces_with_no_usable_embedding_stay_alone() {
        let b = basis(4);
        let faces = vec![
            face(b[0].clone(), 0, 120.0),
            face(b[0].clone(), 1, 120.0),
            face(vec![0.0; D], 2, 120.0),
            face(vec![1.0; 3], 3, 120.0),
            anchored(face(vec![], 4, 120.0), 5),
        ];
        let out = cluster_people(&faces, &FaceParams::default());
        assert_eq!(out.people[0], out.people[1]);
        assert_ne!(out.people[2], out.people[0]);
        assert_ne!(out.people[3], out.people[0]);
        assert_ne!(out.people[2], out.people[3]);
        assert_eq!(out.people[4], Person::Existing(5));
        assert_eq!(out.stats.inert, 3);
    }

    #[test]
    fn result_is_deterministic() {
        let b = basis(24);
        let mut faces = Vec::new();
        for p in 0..4 {
            faces.extend(person(&b[p], &b[4 + p * 5..9 + p * 5], p * 10, 120.0));
        }
        let first = run(&faces);
        for _ in 0..5 {
            assert_eq!(run(&faces), first);
        }
    }
}
