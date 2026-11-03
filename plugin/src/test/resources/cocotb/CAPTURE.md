# cocotb fixtures

Real console output of `make` (stdout and stderr merged) with cocotb 2.1.0 (uv tool, Python 3.12.10) and Icarus Verilog 13.0 on macOS arm64. Paths into the scratchpad of the capture session stay as they were; the tests do not need them to exist.

Command for every fixture: `PATH=$HOME/.local/bin:$PATH make > x.log 2>&1` after `rm -rf sim_build results.xml`. The project is a one-flop `dff` (`dff.sv`) with a Makefile.

`dff.sv`
```systemverilog
module dff(input logic clk, input logic d, output logic q);
  always_ff @(posedge clk) q <= d;
endmodule
```

`Makefile` (this is `logs/m22/smoke/Makefile` with `=` changed to `?=` on the `COCOTB_TEST_MODULES` line; with `=` the environment variable is overwritten by the Makefile and the fixtures that name a module in the environment cannot be reproduced. Every fixture below was made with the `?=` version, `pass-fail.txt` with `test_dff`, which both versions give)
```make
SIM ?= icarus
TOPLEVEL_LANG = verilog
VERILOG_SOURCES = $(PWD)/dff.sv
COMPILE_ARGS += -g2012
COCOTB_TOPLEVEL = dff
COCOTB_TEST_MODULES ?= test_dff
include $(shell cocotb-config --makefiles)/Makefile.sim
```
An alternative that works with the `=` Makefile is `make COCOTB_TEST_MODULES=<module>` (command line variables win over the Makefile); `extra-failures.txt` was made that way. Make exits non-zero because tests fail; that is expected.

| fixture | environment given to make |
|---|---|
| pass-fail.txt | the first smoke project (`logs/m22/smoke/`): tests `passes`, `fails` |
| variants.txt | `COCOTB_TEST_MODULES=test_dff` (7 tests: pass, fail, skip, xfail that fails, xfail that passes, print and `dut._log.info`, `raise ValueError`) |
| two-modules.txt | `PYTHONPATH=<project> COCOTB_TEST_MODULES=test_dff,tests.test_sub` (`tests/` has an empty `__init__.py`) |
| ansi.txt | `COCOTB_ANSI_OUTPUT=1 COCOTB_TEST_MODULES=test_dff` |
| full-format.txt | `COCOTB_REDUCED_LOG_FMT=0 COCOTB_TEST_MODULES=test_dff` |
| sim-exit.txt | `COCOTB_TEST_MODULES=test_exit` (test `dies` calls `os._exit(0)` after printing, so the simulator vanishes mid-test) |
| skip-midway.txt | `COCOTB_TEST_MODULES=test_skip` (test `skips_midway` calls `pytest.skip("not today")` after a `Timer`; round 1 fix, Makefile with `COCOTB_TEST_MODULES ?= test_dff`) |
| long-sim-time.txt | `COCOTB_TEST_MODULES=test_long` (`await Timer(2, unit="ms")`, then `assert False, "late failure"`; time column is `2000000.00ns`, wider than 11) |
| parametrized.txt | `COCOTB_TEST_MODULES=test_param` (`@cocotb.parametrize` over `rate=[1, 1.5]` and two `Param`s named `plain` and `two words`) |
| glued-output.txt | `COCOTB_TEST_MODULES=test_glue` (tests print `.` / `..` with `end=""`, so the text is glued in front of the next log line) |
| extra-failures.txt | `make COCOTB_TEST_MODULES=test_extra` (round 1b: `chained` raises `ValueError` from a `KeyError`, `group` raises an `ExceptionGroup`, `hangs` has `timeout_time=2` and awaits 10 ns (`SimTimeoutError`), `bad_init` is `async def bad_init():` without the `dut` parameter, `last_ok` passes) |

Test sources: `test_dff.py`
```python
import cocotb
from cocotb.clock import Clock
from cocotb.triggers import RisingEdge, FallingEdge, Timer


async def _tick(dut, d):
    cocotb.start_soon(Clock(dut.clk, 10, unit="ns").start())
    dut.d.value = d
    await RisingEdge(dut.clk)
    await FallingEdge(dut.clk)


@cocotb.test()
async def passes(dut):
    await _tick(dut, 1)
    assert dut.q.value == 1


@cocotb.test()
async def fails(dut):
    await _tick(dut, 0)
    assert dut.q.value == 1, "q should be 1"


@cocotb.test(skip=True)
async def skipped(dut):
    pass


@cocotb.test(expect_fail=True)
async def xfail_ok(dut):
    await _tick(dut, 0)
    assert dut.q.value == 1


@cocotb.test(expect_fail=True)
async def xfail_bad(dut):
    await _tick(dut, 1)
    assert dut.q.value == 1


@cocotb.test()
async def chatty(dut):
    print("plain print line")
    dut._log.info("dut logger line")
    await _tick(dut, 1)
    print("another print after the clock")
    assert dut.q.value == 1


@cocotb.test()
async def errors(dut):
    await _tick(dut, 1)
    raise ValueError("boom")
```

`tests/test_sub.py`
```python
import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def sub_pass(dut):
    await Timer(1, unit="ns")


@cocotb.test()
async def sub_fail(dut):
    await Timer(1, unit="ns")
    assert False, "sub failed"
```

`test_exit.py`
```python
import os
import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def before(dut):
    await Timer(1, unit="ns")


@cocotb.test()
async def dies(dut):
    await Timer(1, unit="ns")
    print("about to die", flush=True)
    os._exit(0)
```

The first smoke project uses the shorter `test_dff.py` in `logs/m22/smoke/`.

Round 1 fixtures (Makefile and `dff.sv` as above):

`test_skip.py`
```python
import cocotb
from cocotb.triggers import Timer
import pytest


@cocotb.test()
async def before(dut):
    await Timer(1, unit="ns")


@cocotb.test()
async def skips_midway(dut):
    await Timer(1, unit="ns")
    pytest.skip("not today")


@cocotb.test()
async def after(dut):
    await Timer(1, unit="ns")
```

`test_long.py`
```python
import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def long_fail(dut):
    await Timer(2, unit="ms")
    assert False, "late failure"
```

`test_param.py`
```python
import cocotb
from cocotb import Param
from cocotb.triggers import Timer


@cocotb.parametrize(
    rate=[1, 1.5],
    label=[Param("plain", name="plain"), Param("two", name="two words")],
)
async def test_p(dut, rate, label):
    await Timer(1, unit="ns")
    assert rate != 1.5, "bad rate"
    assert label != "two", "bad label"
```

`test_glue.py`
```python
import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def dots(dut):
    print(".", end="", flush=True)
    await Timer(1, unit="ns")
    print("..", end="", flush=True)


@cocotb.test()
async def dots_fail(dut):
    print("..", end="", flush=True)
    await Timer(1, unit="ns")
    assert False, "dots fail"
```

`test_extra.py`
```python
import cocotb
from cocotb.triggers import Timer


@cocotb.test()
async def chained(dut):
    await Timer(1, unit="ns")
    try:
        raise KeyError("inner")
    except KeyError as e:
        raise ValueError("outer") from e


@cocotb.test()
async def group(dut):
    await Timer(1, unit="ns")
    raise ExceptionGroup("several", [ValueError("a"), TypeError("b")])


@cocotb.test(timeout_time=2, timeout_unit="ns")
async def hangs(dut):
    await Timer(10, unit="ns")


@cocotb.test()
async def bad_init():
    pass


@cocotb.test()
async def last_ok(dut):
    await Timer(1, unit="ns")
```
