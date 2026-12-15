# Counts one hive result file for _hive-sim.yml's tabulate step (moved here from the workflow, B-857, so
# scripts/ci/test_hive_tabulate.py can run it). Arguments:
#   $p        gate_pattern: case-insensitive substring selecting the gated subset ("" = every test)
#   $x        gate_exclude: case-insensitive regex of declared waivers ("" = none)
#   $timedout true when this run logged "simulation timed out"
#   $window   seconds before the cut within which a test counts as cut off, not failed
#   $umbrella exact name of the test that spans the whole run ("" = none)
#   $launched case id -> reason, for the tests whose client never started (hive_launch_failures.py)
#
# Output: one line of ten counts,
#   passed failed gate_passed gate_failed cut_off gate_cut_off no_launch gate_no_launch xfailed xpassed
# then the gated subset's failing names, `--launch--`, the gated never-started names with reasons,
# `--xpass--`, and the names of the waived tests that passed.
#
# The first eight counts are what the workflow computed before B-857. The last two are new: tests that
# reached a verdict and match $x, failed (xfailed) or passed (xpassed), whatever $p is. The enforce step
# (hive_gate_verdict.sh) uses them only when no gate_pattern is set; with a pattern, the gated subset
# already leaves the waived tests out, as before.
def cases: try [.testCases | to_entries[]? | .value + {_id: .key}] catch [];
def launched: ._id as $i | $launched | has($i);
def matches($p): (.name // "") | ascii_downcase | contains($p | ascii_downcase);
def excluded($e):
  if $e == "" then false
  else (.name // "") | test($e; "i")
  end;
def ts: try (sub("\\.[0-9]+"; "") | fromdateiso8601) catch null;
([cases[] | .end // "" | ts | select(. != null)] | max) as $last |
def cut:
  $timedout and (.summaryResult.timeout == true) and $last != null
  and (((.name // "") == $umbrella and $umbrella != "")
       or ((.start // "" | ts) as $s | $s != null and ($last - $s) <= $window));
(cases | map(select(cut | not))) as $judged |
($judged | map(.summaryResult.pass)) as $all |
($judged
  | map(select(matches($p)))
  | map(select(excluded($x) | not))) as $subcases |
($subcases | map(.summaryResult.pass)) as $sub |
($subcases | map(select(.summaryResult.pass == false) | .name // "?")) as $failed_names |
(cases | map(select(cut))) as $cutcases |
($cutcases
  | map(select(matches($p)))
  | map(select(excluded($x) | not))
  | length) as $subcut |
($judged | map(select(.summaryResult.pass == false and launched))) as $nolaunch |
($subcases | map(select(.summaryResult.pass == false and launched))) as $subnolaunch |
($judged | map(select(excluded($x)))) as $waived |
($waived | map(select(.summaryResult.pass == true) | .name // "?")) as $xpass_names |
"\($all | map(select(. == true))  | length) " +
"\($all | map(select(. == false)) | length) " +
"\($sub | map(select(. == true))  | length) " +
"\($sub | map(select(. == false)) | length) " +
"\($cutcases | length) \($subcut) " +
"\($nolaunch | length) \($subnolaunch | length) " +
"\($waived | map(select(.summaryResult.pass == false)) | length) \($xpass_names | length)\n" +
($failed_names | join("\n")) +
"\n--launch--\n" +
($subnolaunch | map("\(.name // "?")  [\($launched[._id])]") | join("\n")) +
"\n--xpass--\n" +
($xpass_names | join("\n"))
