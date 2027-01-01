"""Plays Home Assistant against the Kotlin servers. Run by PythonClientInteropTest."""

import asyncio
import sys

EXPECTED = b"".join((i % 251).to_bytes(2, "little") for i in range(4000))
REPLY = bytes([7]) * 640


async def esphome(port, psk):
    from aioesphomeapi import APIClient, SwitchInfo, VoiceAssistantEventType as Event

    client = APIClient("127.0.0.1", port, "", noise_psk=psk)
    await client.connect(login=True)
    info = await client.device_info()
    assert info.name == "orbit-interop", info
    print("noise handshake + device_info OK:", info.name, info.mac_address)
    entities, _ = await client.list_entities_services()
    names = sorted(e.object_id for e in entities)
    assert names == ["battery_level", "media_player", "mic_mute", "night_dim"], names
    print("entities OK:", names)

    states = asyncio.Event()
    client.subscribe_states(lambda state: states.set())
    await asyncio.wait_for(states.wait(), 5)
    client.switch_command(next(e.key for e in entities if isinstance(e, SwitchInfo) and e.object_id == "mic_mute"), True)

    audio = bytearray()
    stopped = asyncio.Event()
    replied = asyncio.Event()

    async def handle_start(*_args):
        return 0  # audio travels over the API connection

    async def handle_stop(abort):
        assert not abort
        stopped.set()

    async def handle_audio(data, *_args):
        audio.extend(data)

    async def handle_finished(_finished):
        replied.set()

    client.subscribe_voice_assistant(
        handle_start=handle_start,
        handle_stop=handle_stop,
        handle_audio=handle_audio,
        handle_announcement_finished=handle_finished,
    )
    config = await client.get_voice_assistant_configuration(5)
    assert [w.id for w in config.available_wake_words] == ["okay_nabu", "hey_jarvis"]
    finished = await client.send_voice_assistant_announcement_await_response(
        media_id="", timeout=5, text="Dinner is ready"
    )
    assert finished.success
    print("configuration + announcement OK")
    replied.clear()

    await asyncio.wait_for(stopped.wait(), 10)
    assert bytes(audio) == EXPECTED, len(audio)
    print("received", len(audio), "bytes of live audio")
    send = client.send_voice_assistant_event
    send(Event.VOICE_ASSISTANT_RUN_START, None)
    send(Event.VOICE_ASSISTANT_STT_END, {"text": "turn on the lamp"})
    send(Event.VOICE_ASSISTANT_TTS_START, {"text": "Done"})
    send(Event.VOICE_ASSISTANT_TTS_END, {"url": "http://127.0.0.1/unused.wav"})
    send(Event.VOICE_ASSISTANT_RUN_END, None)
    send(Event.VOICE_ASSISTANT_TTS_STREAM_START, None)
    client.send_voice_assistant_audio(REPLY)
    send(Event.VOICE_ASSISTANT_TTS_STREAM_END, None)
    await asyncio.wait_for(replied.wait(), 10)
    print("reply played acknowledgement OK")
    await client.disconnect()


async def wyoming(port):
    from wyoming.asr import Transcript
    from wyoming.audio import AudioChunk, AudioStart, AudioStop
    from wyoming.client import AsyncTcpClient
    from wyoming.info import Describe, Info
    from wyoming.pipeline import PipelineStage, RunPipeline
    from wyoming.satellite import RunSatellite
    from wyoming.snd import Played
    from wyoming.tts import Synthesize

    async with AsyncTcpClient("127.0.0.1", port) as client:
        async def read():
            event = await asyncio.wait_for(client.read_event(), 10)
            assert event is not None, "connection closed"
            return event

        await client.write_event(Describe().event())
        info = Info.from_event(await read())
        assert info.satellite is not None and info.satellite.installed
        print("describe/info OK:", info.satellite.name)
        await client.write_event(RunSatellite().event())

        audio = bytearray()
        while True:
            event = await read()
            if RunPipeline.is_type(event.type):
                run = RunPipeline.from_event(event)
                assert (run.start_stage, run.end_stage) == (PipelineStage.ASR, PipelineStage.TTS)
            elif AudioChunk.is_type(event.type):
                chunk = AudioChunk.from_event(event)
                assert (chunk.rate, chunk.width, chunk.channels) == (16000, 2, 1)
                audio.extend(chunk.audio)
            elif AudioStop.is_type(event.type):
                break
        assert bytes(audio) == EXPECTED, len(audio)
        print("received", len(audio), "bytes of live audio")

        for reply in (
            Transcript(text="turn on the lamp"),
            Synthesize(text="Done"),
            AudioStart(rate=22050, width=2, channels=1),
            AudioChunk(rate=22050, width=2, channels=1, audio=REPLY),
            AudioStop(),
        ):
            await client.write_event(reply.event())
        while not Played.is_type((await read()).type):
            pass
        print("reply played acknowledgement OK")


if __name__ == "__main__":
    if sys.argv[1] == "esphome":
        asyncio.run(esphome(int(sys.argv[2]), sys.argv[3]))
    else:
        asyncio.run(wyoming(int(sys.argv[2])))
