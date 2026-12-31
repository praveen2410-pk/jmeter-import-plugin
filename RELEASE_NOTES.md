# JMeter Script Importer 1.3.1

Hotfix release for **v1.3.0**.

## Fixed
* **Clicking the Test Plan node in JMeter GUI no longer throws `NullPointerException` ("Problem updating GUI"):** `PlanWriter` now initializes `TestPlan.user_defined_variables` (along with `functional_mode=false`, `serialize_threadgroups=false`, and `tearDown_on_shutdown=true`) so `TestPlanGui.configure()` always has a valid `Arguments` element.

## Upgrading
Replace `jmeter-import-plugin-1.3.0.jar` in `<JMETER_HOME>/lib/ext/` with `jmeter-import-plugin-1.3.1.jar` and restart JMeter.
