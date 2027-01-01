"""Optional two-checkout smoke test. Uses local DB, loopback HTTP and simulated Android."""
import asyncio
import json
import logging
from pathlib import Path
import socket
import sys
import tempfile

import uvicorn
from test_unified_optimal_send import phone_env

SCRIPT = """
import { TouchLinkHttpChannel } from './src/server/channels/touchlink-client.ts'
import { createHash } from 'node:crypto'
import assert from 'node:assert/strict'
let data = ''
for await (const chunk of process.stdin) data += chunk
const {config,subid,binding} = JSON.parse(data)
const channel = new TouchLinkHttpChannel(() => config)
const status = await channel.getStatus(subid)
assert.equal(status.attachment_supported,true)
assert.equal(status.binding_version,binding)
for (const [i,name,raw] of [
    [1,'产品.pdf',Buffer.from('%PDF-1.4 ' + 'a'.repeat(600000))],
    [2,'说明.txt',Buffer.from('产品说明')],
    [3,'图片.png',Buffer.from('89504e470d0a1a0a','hex')],
    [4,'视频.mp4',Buffer.from('0000ftyp00000000')]
]) {
    const req = {client_request_id:'test_media_'+i, customer_ref:'stable:quukk2026',
        customer_name:'酷客', expected_last_inbound_seq:0, expected_binding_version:binding,
        verify_ui:true, reply_text:'placeholder', attachment:{name,
            sha256:createHash('sha256').update(raw).digest('hex'), data:raw.toString('base64'), original:i===3}}
    const result = await channel.sendMessage(subid,req)
    assert.equal(result.outbound.status,'ui_displayed',result.error_code)
    assert.notEqual(result.outbound.reply_text,'placeholder')
    assert.equal(result.outbound.verification.attachment.sha256,req.attachment.sha256)
    assert.equal(result.outbound.verification.attachment.customer_ref,req.customer_ref)
    const lookup = await channel.getSendStatus(subid,req.client_request_id)
    assert.equal(lookup.outbound.id,result.outbound.id)
    assert.equal(lookup.outbound.verification.attachment.sha256,req.attachment.sha256)
    assert.equal((await channel.sendMessage(subid,req)).idempotent_replay,true)
    console.log(name,result.outbound.status,'idempotency passed')
}
"""


async def run(superbots: Path):
    logging.disable(logging.INFO)
    with tempfile.TemporaryDirectory() as d:
        gen = phone_env.__wrapped__(Path(d))
        app, client, phone, header, subid, _, binding = await anext(gen)
        phone.confirm = True
        sock = socket.socket()
        sock.bind(("127.0.0.1", 0))
        server = uvicorn.Server(uvicorn.Config(app, log_level="error", lifespan="off"))
        task = asyncio.create_task(server.serve(sockets=[sock]))
        try:
            async with asyncio.timeout(10):
                while not server.started:
                    await asyncio.sleep(.02)
            config = dict(baseUrl=f"http://127.0.0.1:{sock.getsockname()[1]}", token=header["Authorization"].split()[1])
            proc = await asyncio.create_subprocess_exec(
                "node", "--experimental-strip-types", "--input-type=module", "-e", SCRIPT,
                cwd=superbots, stdin=asyncio.subprocess.PIPE,
            )
            await proc.communicate(json.dumps(dict(config=config, subid=subid, binding=binding)).encode())
            assert proc.returncode == 0
            assert sum(c["params"].get("phase") == "commit" for c in phone.rpc_calls) == 4
        finally:
            server.should_exit = True
            await task
            await gen.aclose()


if __name__ == "__main__":
    asyncio.run(run(Path(sys.argv[1])))
