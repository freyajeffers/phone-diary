-- The deletion receipt is a bearer link, not a session endpoint: the owner receives a
-- coded URL and opens it in whatever browser they like, with no parent session. The
-- Round-9 closure revoked execute from anon on the assumption that the portal always
-- looked receipts up authenticated, but getDeletionReceipt uses anonClient() and the
-- link must work signed-out. Grant it back; the code itself remains the only secret.
grant execute on function public.rpc_deletion_receipt_v1(text) to anon;