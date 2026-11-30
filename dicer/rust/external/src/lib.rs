// Since we can only have a single `rust_library` per directory and `Target` needs to be used both
// in the public API and the internal implementation, it must live in a separate crate/directory and
// be re-exported here to avoid circular dependencies.
pub use dicer_rust_external_clerk::{Clerk, ClerkBuilder};
pub use dicer_rust_external_slicelet::{
    AssignedSlicesRef,
    SliceKeyHandle,
    Slicelet,
    SliceletBuilder,
    SliceletBuilderForTest,
};
pub use dicer_rust_external_types::{
    HighSliceKey,
    HighSliceKeyRef,
    ResourceAddress,
    Slice,
    SliceKey,
    SliceKeyBuilder,
    SliceKeyError,
    SliceKeyFingerprintBuilder,
    Target,
};
