# Halo CMM Local Market Configuration

Local market configuration for
[Halo Cross-Media Measurement](https://halo.wfanet.org/).

## Contributing

See
[Dev Standards](https://github.com/world-federation-of-advertisers/cross-media-measurement/blob/main/docs/dev-standards.md)

### Event template changes

The `Build and test` workflow validates the descriptors from GitHub's proposed
merge into `main` and runs again on pushes to `main`. It compares them against
the latest stable release containing both descriptor assets. The checker also
validates field types, annotations, and version ranges.

The compatibility check covers fields marked `population_attribute: true`.
Keep those fields' availability, paths, types, and enum values intact for
published versions. Add or retire population fields in a newer version.
Reporting-only fields, such as Aquila's `common.device_type`, are outside
the published population contract.

To run the checks locally, build the descriptors with `bazel build //...`,
then run `bash tools/validate-event-templates.sh` with JDK 17 or newer, `jq`,
and an authenticated GitHub CLI. The check requires the latest eligible
release to match the tag in
[`tools/event-template-baseline.json`](tools/event-template-baseline.json)
and verifies the downloaded descriptors against the SHA-256 checksums in that
file. After both descriptors are attached to a new release, update the tag and
both checksums in a pull request.

### Publishing a release

Before publishing, check that `Build and test` passed on the exact `main` commit
being tagged. In the `Validate event templates` step, confirm that the baseline
shown is still the latest stable release with both descriptors. If the baseline
has advanced, update the pin and release a commit that passed against the newer
baseline. After publication, the release workflow attaches the descriptor assets.
