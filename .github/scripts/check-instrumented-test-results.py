from pathlib import Path
from xml.etree import ElementTree


# Register each module that must report on every API in the PR matrix.
REQUIRED_MODULES = (
    "integration/navigation",
    "integration/startup",
)


class TestResultTreeBuilder(ElementTree.TreeBuilder):
    def doctype(self, name, public_id, system_id):
        raise ValueError("DOCTYPE is not allowed in test results")


def check_results():
    success = True
    for module in REQUIRED_MODULES:
        result_dir = Path(module) / "build/outputs/androidTest-results/connected/debug"
        reports = sorted(result_dir.rglob("TEST-*.xml"))
        if not reports:
            print(f"- **{module}**: missing test results")
            success = False
            continue

        executed = skipped = failed = 0
        for report in reports:
            try:
                parser = ElementTree.XMLParser(target=TestResultTreeBuilder())
                root = ElementTree.parse(report, parser=parser).getroot()
                if root.tag not in {"testsuite", "testsuites"}:
                    raise ValueError("expected a JUnit test suite")
            except (ElementTree.ParseError, OSError, ValueError) as error:
                print(f"- **{module}**: invalid test report ({error})")
                success = False
                continue

            for test in root.iter("testcase"):
                if test.find("skipped") is not None:
                    skipped += 1
                    continue
                executed += 1
                if test.find("failure") is not None or test.find("error") is not None:
                    failed += 1

        print(f"- **{module}**: {executed} executed, {failed} failed, {skipped} skipped")
        if executed == 0:
            print("  No tests executed.")
        if executed == 0 or failed:
            success = False

    return 0 if success else 1


if __name__ == "__main__":
    raise SystemExit(check_results())
