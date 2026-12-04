use std::cmp::Ordering;
use std::hash::{Hash, Hasher};

use caching_rust_util_testing::test_utils::{
    calculate_hash,
    check_comparison_groups,
    check_equality_groups,
    check_rel_ops,
};

#[derive(Debug)]
struct EqualByTens(i32);

impl PartialEq for EqualByTens {
    fn eq(&self, other: &Self) -> bool {
        self.0 / 10 == other.0 / 10
    }
}

impl Eq for EqualByTens {}

impl Hash for EqualByTens {
    fn hash<H: Hasher>(&self, state: &mut H) {
        (self.0 / 10).hash(state);
    }
}

#[test]
fn check_equality_groups_accepts_equivalence_classes() {
    // Test plan: check that check_equality_groups accepts equivalence classes. In this example,
    // we have two equivalence classes: [10, 11] and [20] for the EqualByTens type.
    let groups = vec![vec![EqualByTens(10), EqualByTens(11)], vec![EqualByTens(20)]];

    check_equality_groups(&groups);
}

/// Distinct keys with deliberately colliding hashes.
#[derive(Debug, PartialEq, Eq)]
struct CollidingKey(i32);

impl Hash for CollidingKey {
    fn hash<H: Hasher>(&self, state: &mut H) {
        0_i32.hash(state);
    }
}

impl Ord for CollidingKey {
    fn cmp(&self, other: &Self) -> Ordering {
        calculate_hash(self).cmp(&calculate_hash(other))
    }
}

impl PartialOrd for CollidingKey {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// Key whose rank does not participate in equality.
#[derive(Debug)]
struct RankedKey {
    value: i32,
    rank: i32,
}

impl PartialEq for RankedKey {
    fn eq(&self, other: &Self) -> bool {
        self.value == other.value
    }
}

impl Eq for RankedKey {}

impl Hash for RankedKey {
    fn hash<H: Hasher>(&self, state: &mut H) {
        self.value.hash(state);
    }
}

impl Ord for RankedKey {
    fn cmp(&self, other: &Self) -> Ordering {
        self.rank.cmp(&other.rank)
    }
}

impl PartialOrd for RankedKey {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// Keys with a cyclic comparison: 0 < 1 < 2 < 0.
#[derive(Debug, PartialEq, Eq, Hash)]
struct CyclicKey(i32);

impl Ord for CyclicKey {
    fn cmp(&self, other: &Self) -> Ordering {
        if self == other {
            Ordering::Equal
        } else if (self.0 + 1) % 3 == other.0 {
            Ordering::Less
        } else {
            Ordering::Greater
        }
    }
}

impl PartialOrd for CyclicKey {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// Unequal keys that both claim to be less than each other.
#[derive(Debug, PartialEq, Eq, Hash)]
struct AsymmetricKey(i32);

impl Ord for AsymmetricKey {
    fn cmp(&self, other: &Self) -> Ordering {
        if self == other {
            Ordering::Equal
        } else {
            Ordering::Less
        }
    }
}

impl PartialOrd for AsymmetricKey {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// Keys with a valid total comparison but an inconsistent partial comparison.
#[derive(Debug, PartialEq, Eq, Hash)]
struct InconsistentPartialKey(i32);

impl Ord for InconsistentPartialKey {
    fn cmp(&self, other: &Self) -> Ordering {
        self.0.cmp(&other.0)
    }
}

// Deliberately violate the trait contract to verify that the comparison checker detects it.
#[allow(clippy::non_canonical_partial_ord_impl)]
impl PartialOrd for InconsistentPartialKey {
    fn partial_cmp(&self, _other: &Self) -> Option<Ordering> {
        None
    }
}

#[test]
fn accepts_sorted_distinct_and_empty_samples() {
    // Test plan: Verify that the helper accepts sorted distinct keys and empty samples.
    check_rel_ops(&[i32::MIN, 0, i32::MAX]);
    check_rel_ops(&[] as &[i32]);
}

#[test]
fn accepts_separate_equal_instances() {
    // Test plan: Verify that the grouped helper accepts equal instances within ordered groups,
    // including a single group and no groups.
    check_comparison_groups(&[
        &[String::new()],
        &[String::from("a"), String::from("a")],
        &[String::from("z")],
    ]);
    check_comparison_groups(&[&[i32::MIN, i32::MIN], &[0, 0], &[i32::MAX, i32::MAX]]);
    check_comparison_groups(&[&[String::from("a"), String::from("a")]]);
    check_comparison_groups(&[&[0]]);
    check_comparison_groups::<i32>(&[]);
}

#[test]
#[should_panic(expected = "equality of")]
fn rejects_equal_instances_in_flat_input() {
    // Test plan: Verify that flat input requires distinct elements.
    check_rel_ops(&[0, 0]);
}

#[test]
fn rejects_incorrect_equality_groups() {
    // Test plan: Verify that the helper rejects unequal values in one group and equal values
    // in different groups, even when comparison agrees with the supplied equality implementation.
    for groups in [vec![&[0, 1][..]], vec![&[0][..], &[0][..]]] {
        assert!(std::panic::catch_unwind(|| check_comparison_groups(&groups)).is_err());
    }
}

#[test]
#[should_panic(expected = "Comparison groups must be nonempty")]
fn rejects_empty_groups() {
    // Test plan: Verify that the helper rejects a group with no samples.
    check_comparison_groups::<i32>(&[&[]]);
}

#[test]
#[should_panic(expected = "comparison of")]
fn rejects_incorrect_order() {
    // Test plan: Verify that the helper rejects input inconsistent with the comparison order.
    check_rel_ops(&[1, 0]);
}

#[test]
#[should_panic(expected = "comparison of")]
fn rejects_hash_collisions() {
    // Test plan: Verify that the helper rejects equal comparisons between unequal keys
    // when comparison uses only their hashes.
    check_rel_ops(&[CollidingKey(1), CollidingKey(2)]);
}

#[test]
#[should_panic(expected = "comparison of")]
fn rejects_comparison_that_separates_equal_instances() {
    // Test plan: Verify that the helper rejects non-equal comparisons between equal keys.
    check_comparison_groups(&[&[RankedKey { value: 1, rank: 0 }, RankedKey { value: 1, rank: 1 }]]);
}

#[test]
#[should_panic(expected = "comparison of")]
fn rejects_cycles() {
    // Test plan: Verify that the helper rejects a cyclic comparison.
    check_rel_ops(&[CyclicKey(0), CyclicKey(1), CyclicKey(2)]);
}

#[test]
#[should_panic(expected = "comparison of")]
fn rejects_inconsistent_signs() {
    // Test plan: Verify that unequal keys cannot both compare as less than each other.
    check_rel_ops(&[AsymmetricKey(0), AsymmetricKey(1)]);
}

#[test]
#[should_panic(expected = "PartialOrd of")]
fn rejects_inconsistent_partial_ordering() {
    // Test plan: Verify that PartialOrd must agree with Ord, including self-comparison.
    check_rel_ops(&[InconsistentPartialKey(0)]);
}
