"""r132 측정 요약 키 시험 - 크래시 실행의 effects · redelivery, 핫 로우 판정(R132-3), pgbench 출력, EXPLAIN (ANALYZE, BUFFERS) 본문 해석. 스택 없이 돈다"""
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)


def load():
    import derive_r132  # 모듈이 없을 때 이 파일의 시험만 실패하게 여기서 불러온다
    return derive_r132


def big_raw(n=3000, **over):
    ids = ["p%d" % i for i in range(n)]
    raw = effects_raw(outbox_payment_ids=ids, done_payment_ids=list(ids), orders_confirmed=n, stock_before=100000, stock_after=100000 - n, expected_stock_drop=n)
    raw.update(over)
    return raw


def effects_raw(**over):
    raw = {"outbox_payment_ids": ["p1", "p2", "p3", "p4"], "done_payment_ids": ["p1", "p2", "p3", "p4"], "ready_payment_ids": [], "orders_confirmed": 4,
           "stock_before": 1000, "stock_after": 996, "expected_stock_drop": 4, "compensations": 0, "dlq_messages": 0, "answered_ok": 4}
    raw.update(over)
    return raw


class CrashEffectsR132Test(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132_effects_clean_run_has_no_missing_and_no_duplicated_stock(self):
        e = self.d.crash_effects(effects_raw())
        self.assertEqual((e["committed"], e["done"], e["missing"], e["left_ready"], e["stock_drop"], e["duplicated_stock"]), (4, 4, 0, 0, 4, 0))

    def test_r132_effects_missing_is_committed_outbox_payments_minus_done_not_the_load_generator_answers(self):
        # 부하 생성기는 5건 모두 200 을 받았다고 답했지만 outbox 행이 있는 결제 한 건이 DONE 이 아니다 - 빠진 것은 outbox 기준으로 센다
        e = self.d.crash_effects(effects_raw(done_payment_ids=["p1", "p2", "p3"], ready_payment_ids=["p4"], orders_confirmed=3, stock_after=997, answered_ok=5))
        self.assertEqual((e["committed"], e["done"], e["missing"], e["left_ready"]), (4, 3, 1, 1))

    def test_r132_effects_committed_counts_each_payment_once_even_with_two_outbox_rows(self):
        e = self.d.crash_effects(effects_raw(outbox_payment_ids=["p1", "p1", "p2", "p3", "p4"]))
        self.assertEqual(e["committed"], 4)

    def test_r132_effects_done_counts_only_committed_payments(self):
        e = self.d.crash_effects(effects_raw(done_payment_ids=["p1", "p2", "p3", "p4", "other"]))
        self.assertEqual((e["done"], e["missing"]), (4, 0))

    def test_r132_effects_duplicated_stock_is_stock_drop_minus_expected_drop(self):
        e = self.d.crash_effects(effects_raw(stock_after=994))
        self.assertEqual((e["stock_drop"], e["expected_stock_drop"], e["duplicated_stock"]), (6, 4, 2))

    def test_r132_effects_a_stock_drop_below_expected_is_a_negative_duplicated_stock(self):
        e = self.d.crash_effects(effects_raw(stock_after=998))
        self.assertEqual(e["duplicated_stock"], -2)

    def test_r132_effects_carries_orders_compensations_and_dead_letters_unchanged(self):
        e = self.d.crash_effects(effects_raw(orders_confirmed=3, compensations=2, dlq_messages=5))
        self.assertEqual((e["orders_confirmed"], e["compensations"], e["dlq_messages"]), (3, 2, 5))

    def test_r132_effects_has_every_key_of_the_goal_row(self):
        e = self.d.crash_effects(effects_raw())
        for k in ("committed", "done", "orders_confirmed", "left_ready", "stock_drop", "expected_stock_drop", "compensations", "dlq_messages", "missing", "duplicated_stock"):
            self.assertIn(k, e)

    def test_r132_effects_verdict_holds_only_when_every_number_of_the_rule_is_zero_or_equal(self):
        self.assertTrue(self.d.crash_verdict(self.d.crash_effects(big_raw()), settled=True)["supported"])
        ready = big_raw()["outbox_payment_ids"][0]
        for over in ({"done_payment_ids": big_raw()["done_payment_ids"][1:], "ready_payment_ids": [ready], "orders_confirmed": 2999, "stock_after": 100000 - 2999}, {"stock_after": 100000 - 3002},
                     {"compensations": 1}, {"dlq_messages": 1}, {"orders_confirmed": 2999}):
            self.assertFalse(self.d.crash_verdict(self.d.crash_effects(big_raw(**over)), settled=True)["supported"], over)
        self.assertFalse(self.d.crash_verdict(self.d.crash_effects(big_raw()), settled=False)["supported"])

    def test_r132_effects_verdict_needs_at_least_3000_committed_payments(self):
        ids = ["p%d" % i for i in range(2999)]
        e = self.d.crash_effects(effects_raw(outbox_payment_ids=ids, done_payment_ids=ids, orders_confirmed=2999, stock_before=10000, stock_after=10000 - 2999, expected_stock_drop=2999))
        self.assertFalse(self.d.crash_verdict(e, settled=True)["supported"])


class CrashRedeliveryR132Test(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132_redelivery_counts_skip_log_lines_of_every_log_text(self):
        a = "x PAYMENT_APPROVED_SKIP y\nother line\n[PAYMENT_APPROVED_SKIP] READY 가 아니라 건너뜀\n"
        b = "[PAYMENT_APPROVED_SKIP] again\n"
        self.assertEqual(self.d.consumer_skips([a, b]), 3)

    def test_r132_redelivery_without_skip_lines_is_zero(self):
        self.assertEqual(self.d.consumer_skips(["PAYMENT_EVENT_CONSUMED a\n", ""]), 0)

    def test_r132_redelivery_republished_rows_are_outbox_ids_seen_more_than_once_on_the_topic(self):
        out = "outbox-id:a1\tk1\t{}\noutbox-id:b2\tk2\t{}\noutbox-id:a1\tk1\t{}\noutbox-id:a1\tk1\t{}\n"
        ids = self.d.parse_outbox_ids(out)
        self.assertEqual(ids, ["a1", "b2", "a1", "a1"])
        self.assertEqual(self.d.republished_rows(ids), 1)

    def test_r132_redelivery_parse_outbox_ids_reads_the_header_among_other_headers_and_skips_records_without_it(self):
        out = "traceid:t9,outbox-id:c3,x:y\tk\t{}\nNO_HEADERS\tk\t{}\n"
        self.assertEqual(self.d.parse_outbox_ids(out), ["c3"])

    def test_r132_redelivery_every_id_once_is_zero(self):
        self.assertEqual(self.d.republished_rows(["a", "b", "c"]), 0)


class HotrowVerdictR132Test(unittest.TestCase):
    def setUp(self):
        self.d = load()

    @staticmethod
    def app(cond=(3, 4), ledger=(0, 0), rate=200, achieved=None):
        achieved = achieved or (rate,) * 4
        names = [("flash", 1), ("cond", 1), ("flash", 2), ("cond", 2)]
        peaks = {("flash", 1): ledger[0], ("cond", 1): cond[0], ("flash", 2): ledger[1], ("cond", 2): cond[1]}
        return [{"arm": a, "pair": p, "lock_wait_peak": peaks[(a, p)], "confirmed_per_s": achieved[i], "target_rps": rate} for i, (a, p) in enumerate(names)]

    @staticmethod
    def db(cond64=(3, 5), ledger64=(0, 0), cond_tps=(1000.0, 1100.0), ledger_tps=(1600.0, 1700.0)):
        cells = []
        for rep in (1, 2):
            cells.append({"arm": "cond", "clients": 64, "repeat": rep, "tps": cond_tps[rep - 1], "lock_wait_peak": cond64[rep - 1]})
            cells.append({"arm": "ledger", "clients": 64, "repeat": rep, "tps": ledger_tps[rep - 1], "lock_wait_peak": ledger64[rep - 1]})
            cells.append({"arm": "cond", "clients": 8, "repeat": rep, "tps": 1.0, "lock_wait_peak": 0})
        return cells

    def verdict(self, **kw):
        return self.d.hotrow_verdict({"200": kw.get("a200", self.app()), "300": kw.get("a300", self.app(rate=300))}, kw.get("db", self.db()))

    def test_r132_verdict_has_the_keys_of_the_verdict_file(self):
        v = self.verdict()
        self.assertEqual(v["rule"], "R132-3")
        self.assertEqual(set(v["app"]), {"200", "300"})
        a = v["app"]["200"]
        self.assertEqual((len(a["cond_lock_wait_peak"]), len(a["ledger_lock_wait_peak"]), len(a["under_target"])), (2, 2, 4))
        self.assertEqual((len(v["db"]["cond_tps_64"]), len(v["db"]["ledger_tps_64"])), (2, 2))

    def test_r132_verdict_app_supported_when_both_pairs_have_cond_peak_3_or_more_and_ledger_peak_0(self):
        self.assertTrue(self.verdict()["app"]["200"]["supported"])

    def test_r132_verdict_a_conditional_peak_of_2_in_one_pair_is_not_supported(self):
        self.assertFalse(self.verdict(a200=self.app(cond=(2, 5)))["app"]["200"]["supported"])
        self.assertFalse(self.verdict(a200=self.app(cond=(5, 2)))["app"]["200"]["supported"])

    def test_r132_verdict_a_ledger_peak_of_1_in_one_pair_is_not_supported(self):
        self.assertFalse(self.verdict(a200=self.app(ledger=(1, 0)))["app"]["200"]["supported"])

    def test_r132_verdict_rates_are_judged_separately(self):
        v = self.verdict(a200=self.app(cond=(0, 0)), a300=self.app(rate=300))
        self.assertFalse(v["app"]["200"]["supported"])
        self.assertTrue(v["app"]["300"]["supported"])

    def test_r132_verdict_an_under_target_run_is_flagged_not_dropped_and_its_pair_is_not_support(self):
        v = self.verdict(a200=self.app(achieved=(200, 179.9, 200, 200)))["app"]["200"]
        self.assertEqual(v["under_target"], [False, True, False, False])
        self.assertEqual(v["cond_lock_wait_peak"], [3, 4])
        self.assertFalse(v["supported"])
        self.assertEqual(v["pairs_under_target"], [1])

    def test_r132_verdict_exactly_90_percent_of_target_is_not_under_target(self):
        v = self.verdict(a200=self.app(achieved=(180, 180, 180, 180)))["app"]["200"]
        self.assertEqual(v["under_target"], [False] * 4)
        self.assertTrue(v["supported"])

    def test_r132_verdict_db_supported_at_64_clients_with_peaks_and_tps_ratio_1_5(self):
        v = self.verdict(db=self.db(cond_tps=(1000.0, 1000.0), ledger_tps=(1500.0, 1500.0)))["db"]
        self.assertTrue(v["supported"])
        self.assertEqual((v["cond_tps_64"], v["ledger_tps_64"]), ([1000.0, 1000.0], [1500.0, 1500.0]))

    def test_r132_verdict_db_ratio_just_under_1_5_in_one_repeat_is_not_supported(self):
        self.assertFalse(self.verdict(db=self.db(cond_tps=(1000.0, 1000.0), ledger_tps=(1499.0, 1700.0)))["db"]["supported"])

    def test_r132_verdict_db_needs_peak_3_in_both_repeats_and_a_ledger_peak_of_0(self):
        self.assertFalse(self.verdict(db=self.db(cond64=(2, 9)))["db"]["supported"])
        self.assertFalse(self.verdict(db=self.db(ledger64=(0, 1)))["db"]["supported"])

    def test_r132_verdict_db_only_reads_the_64_client_cells(self):
        cells = self.db() + [{"arm": "cond", "clients": 128, "repeat": 1, "tps": 1.0, "lock_wait_peak": 99}]
        self.assertEqual(self.verdict(db=cells)["db"]["cond_tps_64"], [1000.0, 1100.0])


class PgbenchR132Test(unittest.TestCase):
    OUT = """pgbench (16.4)
transaction type: /scripts/cond.sql
scaling factor: 1
query mode: prepared
number of clients: 8
number of threads: 4
maximum number of tries: 1
duration: 3 s
number of transactions actually processed: 29418
number of failed transactions: 0 (0.000%)
latency average = 0.815 ms
initial connection time = 21.504 ms
tps = 9815.512 (without initial connection time)
"""

    def setUp(self):
        self.d = load()

    def test_r132_pgbench_reads_tps_and_average_latency(self):
        r = self.d.parse_pgbench(self.OUT)
        self.assertEqual((r["tps"], r["latency_ms"]), (9815.512, 0.815))

    def test_r132_pgbench_reads_transactions_and_failures(self):
        r = self.d.parse_pgbench(self.OUT)
        self.assertEqual((r["transactions"], r["failed"]), (29418, 0))

    def test_r132_pgbench_old_format_uses_the_excluding_connections_tps(self):
        old = "latency average = 1.250 ms\ntps = 800.1 (including connections establishing)\ntps = 801.5 (excluding connections establishing)\n"
        self.assertEqual(self.d.parse_pgbench(old)["tps"], 801.5)

    def test_r132_pgbench_without_a_tps_line_raises_instead_of_returning_zero(self):
        with self.assertRaises(ValueError):
            self.d.parse_pgbench("pgbench: error: connection to server failed\n")


PLAN_LIST = """Limit  (cost=0.42..4.93 rows=20 width=120) (actual time=0.031..0.080 rows=20 loops=1)
  Buffers: shared hit=23 read=2
  ->  Index Scan using idx_product_category_id_desc on product  (cost=0.42..2000.00 rows=8000 width=120) (actual time=0.030..0.075 rows=20 loops=1)
        Buffers: shared hit=23 read=2
Planning:
  Buffers: shared hit=480 read=9
Planning Time: 0.300 ms
Execution Time: 0.123 ms
"""

PLAN_SORT = """Limit  (cost=900.00..900.05 rows=20 width=120) (actual time=11.500..11.510 rows=20 loops=1)
  Buffers: shared hit=1000
  ->  Sort  (cost=900.00..920.00 rows=8000 width=120) (actual time=11.498..11.503 rows=20 loops=1)
        Sort Key: category, id DESC
        Sort Method: top-N heapsort  Memory: 30kB
        Buffers: shared hit=1000
        ->  Seq Scan on product  (cost=0.00..700.00 rows=8000 width=120) (actual time=0.010..6.000 rows=8000 loops=1)
              Buffers: shared hit=1000
Planning Time: 0.250 ms
Execution Time: 11.600 ms
"""


class ExplainR132Test(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132_explain_index_plan_has_no_sort_and_reads_execution_time_and_top_rows(self):
        r = self.d.parse_explain(PLAN_LIST)
        self.assertEqual((r["has_sort"], r["execution_ms"], r["rows"]), (False, 0.123, 20))

    def test_r132_explain_sort_node_is_detected_but_the_sort_key_and_method_lines_alone_are_not(self):
        self.assertTrue(self.d.parse_explain(PLAN_SORT)["has_sort"])
        self.assertFalse(self.d.parse_explain("Limit (cost=1..2 rows=1 width=1) (actual time=0.1..0.2 rows=1 loops=1)\n  Sort Key: id\n  Sort Method: quicksort\nExecution Time: 1.0 ms\n")["has_sort"])

    def test_r132_explain_incremental_sort_counts_as_a_sort_node(self):
        t = "Incremental Sort  (cost=1..2 rows=1 width=1) (actual time=0.1..0.2 rows=1 loops=1)\n  Sort Key: a, b\nExecution Time: 1.0 ms\n"
        self.assertTrue(self.d.parse_explain(t)["has_sort"])

    def test_r132_explain_buffers_come_from_the_top_node_not_from_the_planning_line(self):
        r = self.d.parse_explain(PLAN_LIST)
        self.assertEqual((r["shared_hit"], r["shared_read"]), (23, 2))

    def test_r132_explain_buffers_without_read_means_zero_reads(self):
        r = self.d.parse_explain(PLAN_SORT)
        self.assertEqual((r["shared_hit"], r["shared_read"]), (1000, 0))

    def test_r132_explain_rows_max_is_the_largest_actual_rows_times_loops_of_any_node(self):
        r = self.d.parse_explain(PLAN_SORT)
        self.assertEqual((r["rows"], r["rows_max"]), (20, 8000))
        loops = "Nested Loop (cost=1..2 rows=1 width=1) (actual time=0.1..0.2 rows=5 loops=1)\n  ->  Index Scan on t (cost=1..2 rows=1 width=1) (actual time=0.1..0.2 rows=3 loops=10)\nExecution Time: 1.0 ms\n"
        self.assertEqual(self.d.parse_explain(loops)["rows_max"], 30)

    def test_r132_explain_without_an_execution_time_line_raises(self):
        with self.assertRaises(ValueError):
            self.d.parse_explain("Seq Scan on product (cost=0..1 rows=1 width=1)\n")

    def test_r132_explain_median_run_is_the_run_with_the_median_execution_time(self):
        runs = [{"execution_ms": x} for x in (5.0, 1.0, 3.0, 9.0, 2.0)]
        self.assertEqual(self.d.median_run(runs)["execution_ms"], 3.0)

    def test_r132_explain_median_run_of_an_even_count_takes_the_lower_middle(self):
        self.assertEqual(self.d.median_run([{"execution_ms": x} for x in (4.0, 1.0, 3.0, 2.0)])["execution_ms"], 2.0)


class LockSamplerR132Test(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132_sampler_peak_and_mean_come_from_integer_lines_and_other_lines_are_ignored(self):
        r = self.d.lock_wait_stats("0\n0\n3\n1\n\nERROR: x\n0\n")
        self.assertEqual((r["peak"], r["samples"], r["mean"]), (3, 5, 0.8))

    def test_r132_sampler_without_any_sample_has_no_peak(self):
        r = self.d.lock_wait_stats("")
        self.assertEqual((r["peak"], r["samples"]), (None, 0))


if __name__ == "__main__":
    unittest.main()
