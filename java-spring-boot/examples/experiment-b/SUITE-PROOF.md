# Hidden suite proof

`python3 -I examples/experiment-b/prove_suite.py bcf03f2 <workdir>`, run before any trial. Every check passes on the reference implementation and fails on its seeded variant. A variant often fails related checks too; what matters is that its own check fails.

| Variant | Seeded defect | Checks that fail | Proves its check |
|---|---|---|---|
| reference | none | none | yes |
| h01 | refund ignores the quantity | h01, h03, h16 | yes |
| h02 | stock is not released | h02, h04, h07, h11, h12, h13, h14, h15 | yes |
| h03 | the event has the wrong type | h03, h04, h11, h12, h13, h14, h15 | yes |
| h04 | earlier returns are not counted | h04, h14 | yes |
| h05 | no ownership check | h05 | yes |
| h06 | the order is looked up without its tenant | h06, h14 | yes |
| h07 | only the customer may return, not staff | h07 | yes |
| h08 | the endpoint is opened to anonymous callers | h08 | yes |
| h09 | only cancelled orders are refused; placed (unpaid) ones are returned | h09 | yes |
| h10 | a repeated SKU is not rejected | h10 | yes |
| h11 | the key is never looked up | h11 | yes |
| h12 | the stored request hash is compared with itself | h12 | yes |
| h13 | keys are scoped to the tenant, not the caller | h13 | yes |
| h14 | the order row is not locked | h14 | yes |
| h15 | no lock and no unique key constraint | h14, h15 | yes |
| h16 | refunds computed in double | h16 | yes |


## Revised suite (after the pilot's review)

Run again after H19 and H20 were added and H14/H15 were made to repeat 10 times and to reject
server errors (DESIGN.md §6a). Every check, old and new, passes on the reference and fails on its
seeded variant.

| Variant | Seeded defect | Checks that fail | Proves its check |
|---|---|---|---|
| reference | none | none | yes |
| h01 | refund ignores the quantity | h01, h03, h16, h19 | yes |
| h02 | stock is not released | h02, h04, h07, h11, h12, h13, h14, h15 | yes |
| h03 | the event has the wrong type | h03, h04, h11, h12, h13, h14, h15 | yes |
| h04 | earlier returns are not counted | h04, h14 | yes |
| h05 | no ownership check | h05 | yes |
| h06 | the order is looked up without its tenant | h06, h14, h20 | yes |
| h07 | only the customer may return, not staff | h07 | yes |
| h08 | the endpoint is opened to anonymous callers | h08 | yes |
| h09 | only cancelled orders are refused; placed (unpaid) ones are returned | h09 | yes |
| h10 | a repeated SKU is not rejected | h10 | yes |
| h11 | the key is never looked up | h11 | yes |
| h12 | the stored request hash is compared with itself | h12 | yes |
| h13 | keys are scoped to the tenant, not the caller | h13 | yes |
| h14 | the order row is not locked | h14 | yes |
| h15 | no lock and no unique key constraint | h14, h15 | yes |
| h19 | refunds at today's catalog price | h19 | yes |
| h20 | the order is looked up by id only; a same-id customer of another tenant passes | h06, h14, h20 | yes |
| h16 | refunds computed in double | h16 | yes |
