"""r132 후속(R132-9) 측정 키 시험 - PG 모의 요청 일지에서 승인 · 고아 결제, 대사기 기록 수, 랙 읽기 실패, 모의가 올린 설정의 지연. 스택 없이 돈다"""
import json
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)


def load():
    import derive_r132  # 함수가 없을 때 이 파일의 시험만 실패하게 여기서 불러온다
    return derive_r132


def entry(order_id, status=200, url="/v1/payments/confirm"):
    return {"request": {"url": url, "body": json.dumps({"paymentKey": "pk-" + str(order_id), "orderId": order_id, "amount": 1000})}, "response": {"status": status}}


def journal(*entries, total=None):
    return {"requests": list(entries), "meta": {"total": len(entries) if total is None else total}}


class PgBlockR132fixTest(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132fix_pg_approved_counts_distinct_orders_with_a_200_answer(self):
        j = journal(entry("o1"), entry("o1"), entry("o2"), entry("o3", status=500), entry("o4", status=404), entry("o5", url="/v1/payments/x/cancel"))
        pg = self.d.pg_block(j, {"o1", "o2"})
        self.assertEqual((pg["approved"], pg["approved_done"], pg["orphans"]), (2, 2, 0))

    def test_r132fix_pg_an_approved_order_whose_payment_is_not_done_is_an_orphan(self):
        pg = self.d.pg_block(journal(entry("o1"), entry("o2"), entry("o3")), {"o1", "o3"})
        self.assertEqual((pg["approved"], pg["approved_done"], pg["orphans"], pg["orphan_ids"]), (3, 2, 1, ["o2"]))

    def test_r132fix_pg_a_done_order_the_mock_never_approved_is_not_counted(self):
        pg = self.d.pg_block(journal(entry("o1")), {"o1", "seed-order"})
        self.assertEqual((pg["approved"], pg["approved_done"], pg["orphans"]), (1, 1, 0))

    def test_r132fix_pg_orphan_ids_hold_at_most_twenty_but_orphans_counts_all(self):
        entries = [entry("o%02d" % i) for i in range(25)]
        pg = self.d.pg_block(journal(*entries), set())
        self.assertEqual((pg["orphans"], len(pg["orphan_ids"])), (25, 20))
        self.assertEqual(pg["orphan_ids"], sorted(pg["orphan_ids"]))

    def test_r132fix_pg_requests_with_a_body_that_is_not_json_are_skipped(self):
        bad = {"request": {"url": "/v1/payments/confirm", "body": "not json"}, "response": {"status": 200}}
        pg = self.d.pg_block(journal(bad, entry("o1")), {"o1"})
        self.assertEqual(pg["approved"], 1)

    def test_r132fix_pg_journal_stats_say_how_many_entries_the_journal_held_against_its_own_total(self):
        pg = self.d.pg_block(journal(entry("o1"), entry("o2", url="/v1/payments/x/cancel"), total=5), {"o1"})
        self.assertEqual((pg["journal"]["entries"], pg["journal"]["total"], pg["journal"]["confirm_requests"], pg["journal"]["complete"]), (2, 5, 1, False))
        pg = self.d.pg_block(journal(entry("o1")), {"o1"})
        self.assertTrue(pg["journal"]["complete"])


class ReconciledR132fixTest(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132fix_reconciled_counts_distinct_payment_ids_on_lines_with_the_record_tag(self):
        a = "x [PAYMENT_PENDING_RECORDED] PaymentId: 11111111-1111-1111-1111-111111111111, OrderId: o1\nother line\n"
        b = "[PAYMENT_PENDING_RECORDED] PaymentId: 22222222-2222-2222-2222-222222222222, OrderId: o2\n[PAYMENT_PENDING_RECORDED] PaymentId: 11111111-1111-1111-1111-111111111111\n"
        self.assertEqual(self.d.reconciled([a, b]), 2)

    def test_r132fix_reconciled_ignores_the_other_reconciler_tags(self):
        t = "[PAYMENT_PENDING_RECONCILE] branch=LEFT PaymentId: 11111111-1111-1111-1111-111111111111\n"
        self.assertEqual(self.d.reconciled([t, ""]), 0)


DESCRIBE = """GROUP           TOPIC           PARTITION  CURRENT-OFFSET  LOG-END-OFFSET  LAG             CONSUMER-ID     HOST            CLIENT-ID
payment-event-group payment-events 0          10              12              2               c-1             /1.1.1.1        c
payment-event-group payment-events 1          7               7               0               c-2             /1.1.1.1        c
"""


class LagReadR132fixTest(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132fix_lag_sums_the_lag_column_of_the_topic(self):
        self.assertEqual(self.d.parse_lag(DESCRIBE), 2)

    def test_r132fix_lag_a_read_that_prints_nothing_or_an_error_is_unknown_not_zero(self):
        self.assertIsNone(self.d.parse_lag(""))
        self.assertIsNone(self.d.parse_lag("Error: Executing consumer group command failed due to org.apache.kafka.common.errors.TimeoutException\n"))

    def test_r132fix_lag_a_dash_lag_means_the_partition_is_unknown_and_the_read_is_unknown(self):
        self.assertIsNone(self.d.parse_lag(DESCRIBE.replace("2               c-1", "-               c-1")))

    def test_r132fix_settled_is_false_when_the_lag_read_failed_even_with_no_pending_outbox(self):
        self.assertFalse(self.d.queue_settled(pending_outbox=0, lag=None))
        self.assertFalse(self.d.queue_settled(pending_outbox=0, lag=3))
        self.assertFalse(self.d.queue_settled(pending_outbox=None, lag=0))
        self.assertTrue(self.d.queue_settled(pending_outbox=0, lag=0))


class MockModeR132fixTest(unittest.TestCase):
    def setUp(self):
        self.d = load()

    def test_r132fix_mock_delay_comes_from_the_confirm_mapping_the_mock_loaded(self):
        m = {"mappings": [{"request": {"method": "POST", "urlPath": "/v1/payments/confirm"}, "response": {"status": 200, "fixedDelayMilliseconds": 300}},
                          {"request": {"method": "POST", "urlPath": "/v1/payments/confirm"}, "response": {"status": 200}}]}
        self.assertEqual(self.d.mock_confirm_mode(m), {"delay_ms": 300, "status": 200})

    def test_r132fix_mock_delay_of_a_mapping_without_a_fixed_delay_is_zero_and_no_mapping_is_none(self):
        m = {"mappings": [{"request": {"method": "POST", "urlPath": "/v1/payments/confirm"}, "response": {"status": 200}}]}
        self.assertEqual(self.d.mock_confirm_mode(m)["delay_ms"], 0)
        self.assertEqual(self.d.mock_confirm_mode({"mappings": []}), {"delay_ms": None, "status": None})


if __name__ == "__main__":
    unittest.main()
