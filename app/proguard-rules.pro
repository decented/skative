# Add project specific ProGuard rules here.
#
# Minification is deliberately OFF for the release build right now
# (`isMinifyEnabled = false` in app/build.gradle.kts, `signingConfigs.release`
# block) so a dogfooding crash still comes with a readable stack trace — see
# docs/RELEASING.md §3. This file is the stock placeholder; no rules are
# needed while that stays false.
#
# Before minification is ever turned on, this needs real keep rules, not
# just this comment:
#   - kotlinx.serialization: every project `@Serializable` type needs its
#     generated `$serializer` and `Companion` kept (R8 can strip the
#     reflection-visible serializer objects the runtime looks up by name).
#   - Room: check whether Room's own consumer ProGuard rules (bundled with
#     the dependency) are sufficient, or whether generated DAO/entity
#     classes need explicit keeps.
#   - Media3: same check for Media3's consumer rules against however this
#     app uses ExoPlayer/transformer.
