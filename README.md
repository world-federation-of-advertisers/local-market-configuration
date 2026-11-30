# Halo CMM Local Market Configuration

Local market configuration for
[Halo Cross-Media Measurement](https://halo.wfanet.org/).

## Contributing

See
[Dev Standards](https://github.com/world-federation-of-advertisers/cross-media-measurement/blob/main/docs/dev-standards.md)

### Event template changes

Pull request and release checks validate the built Aquila and Origin event
descriptors and compare them with a pinned published release. A change to a
reporting field must preserve its behavior in supported versions. Add or retire
fields in a newer version rather than changing an existing version's field or
enum values. Aquila v4 is excluded because no model line uses it.

To run the checks locally, build the descriptors with `bazel build //...`,
then run `bash tools/validate-event-templates.sh` with JDK 17 or newer. Update
the baseline release and checksums in that script when a newer release's
versions need to be protected.
