import { getModules } from "@valenced/modules/finders";
import { withProps } from "@valenced/modules/finders/filters";
import { callNativeMethod, getNativeModule } from "@valenced/modules/native";
import { React, ReactNative } from "@valenced/react";

const { useCallback, useEffect, useMemo, useRef, useState } = React;
const { ActivityIndicator, Pressable, ScrollView, Text, View } = ReactNative;

const BRAND = "#5865f2";

interface Word {
	word: string;
	start: number;
	end: number;
}

interface Line {
	start: number;
	end: number;
	words: Word[];
}

interface Attachment {
	url?: string;
	filename?: string;
	waveform?: string;
	duration_secs?: number;
}

interface Message {
	id?: string;
	attachments?: Attachment[];
	author?: { username?: string };
}

type Transcript =
	| { status: "working" }
	| { status: "done"; lines: Line[]; duration: number }
	| { status: "error"; error: string };

interface PlayerState {
	ready: boolean;
	playing: boolean;
	position: number;
	duration: number;
	error?: string;
}

const transcripts = new Map<string, Transcript>();

function voiceAttachment(message: Message | undefined): Attachment | undefined {
	return message?.attachments?.find(item => item && item.waveform !== undefined && item.url);
}

function groupWords(words: Word[]): Line[] {
	const lines: Line[] = [];
	let current: Line | null = null;

	for (const word of words) {
		const previous = current?.words[current.words.length - 1];
		const gap = previous ? word.start - previous.end : 0;
		const tooLong = current ? word.end - current.start > 8 : false;
		const sentenceEnd = previous ? /[.!?]$/.test(previous.word) && (current?.words.length ?? 0) >= 3 : false;

		if (!current || gap > 0.7 || tooLong || sentenceEnd) {
			current = { start: word.start, end: word.end, words: [word] };
			lines.push(current);
		} else {
			current.words.push(word);
			current.end = word.end;
		}
	}

	return lines;
}

function activeLine(lines: Line[], time: number): number {
	let low = 0;
	let high = lines.length - 1;
	let found = -1;

	while (low <= high) {
		const middle = (low + high) >> 1;
		if (lines[middle].start <= time) {
			found = middle;
			low = middle + 1;
		} else {
			high = middle - 1;
		}
	}

	if (found === -1) return -1;
	return time <= lines[found].end + 0.4 ? found : found + 1;
}

function clock(seconds: number): string {
	const total = Math.max(0, Math.floor(seconds));
	return `${Math.floor(total / 60)}:${String(total % 60).padStart(2, "0")}`;
}

function palette(theme: string) {
	const dark = theme !== "light";
	return {
		card: dark ? "#232428" : "#ffffff",
		text: dark ? "#dbdee1" : "#2e3338",
		muted: dark ? "#a3a6aa" : "#5c5e66",
		border: dark ? "#2b2d31" : "#e3e5e8",
		activeBackground: dark ? "rgba(88,101,242,0.22)" : "rgba(88,101,242,0.12)",
		close: dark ? "#b5bac1" : "#4e5058",
	};
}

let mediaStore: Record<string, unknown> | undefined;
const cleanups: Array<() => void> = [];

function storeGetter(): Record<string, unknown> | undefined {
	const getState = mediaStore?.getState as (() => Record<string, unknown>) | undefined;
	return getState?.call(mediaStore);
}

function useTranscript(url: string, messageId: string): Transcript {
	const [state, setState] = useState<Transcript>(() => transcripts.get(messageId) ?? { status: "working" });

	useEffect(() => {
		const cached = transcripts.get(messageId);
		if (cached) {
			setState(cached);
			return;
		}

		let cancelled = false;
		let timer: ReturnType<typeof setInterval> | undefined;

		const run = async () => {
			try {
				const id = await callNativeMethod("app.voicetranscript.start", [url]);
				timer = setInterval(async () => {
					const raw = await callNativeMethod("app.voicetranscript.poll", [id]);
					if (cancelled || !raw) return;
					const parsed = JSON.parse(raw) as { ok?: boolean; text?: string; words?: Word[]; duration?: number; error?: string };
					if (parsed.error) {
						const failed: Transcript = { status: "error", error: parsed.error };
						transcripts.set(messageId, failed);
						if (!cancelled) setState(failed);
						clearInterval(timer);
					} else if (parsed.ok && parsed.words) {
						const done: Transcript = {
							status: "done",
							lines: groupWords(parsed.words),
							duration: parsed.duration ?? parsed.words[parsed.words.length - 1]?.end ?? 0,
						};
						transcripts.set(messageId, done);
						if (!cancelled) setState(done);
						clearInterval(timer);
					}
				}, 600);
			} catch (e) {
				const failed: Transcript = { status: "error", error: String(e).slice(0, 120) };
				transcripts.set(messageId, failed);
				if (!cancelled) setState(failed);
			}
		};

		void run();

		return () => {
			cancelled = true;
			if (timer) clearInterval(timer);
		};
	}, [url, messageId]);

	return state;
}

interface PanelProps {
	message: Message;
	theme: string;
	onClose: () => void;
}

function TranscriptPanel(props: PanelProps) {
	const { message, theme, onClose } = props;
	const attachment = voiceAttachment(message);
	const messageId = String(message.id ?? "");
	const url = attachment?.url ?? "";
	const duration = attachment?.duration_secs ?? 0;
	const colors = useMemo(() => palette(theme), [theme]);

	const transcript = useTranscript(url, messageId);
	const [player, setPlayer] = useState<PlayerState>({ ready: false, playing: false, position: 0, duration: 0 });
	const [position, setPosition] = useState(0);
	const [playing, setPlaying] = useState(false);
	const [clientPlaying, setClientPlaying] = useState(false);
	const [autoScroll, setAutoScroll] = useState(true);

	const lastManualScroll = useRef(0);
	const scrollRef = useRef<{ scrollTo: (options: { y: number; animated?: boolean }) => void } | null>(null);
	const offsets = useRef<number[]>([]);
	const active = transcript.status === "done" ? activeLine(transcript.lines, position) : -1;

	useEffect(() => {
		let cancelled = false;
		const tick = async () => {
			const raw = await callNativeMethod("app.voicetranscript.player.state", []);
			if (cancelled) return;

			let mine: PlayerState | undefined;
			try {
				mine = JSON.parse(raw) as PlayerState;
				setPlayer(mine);
			} catch {}

			const store = storeGetter();
			const progress = store?.progress as { time?: number } | undefined;
			const source = store?.activeMediaPlayerSource as { messageId?: string } | undefined;
			const storeIsThisMessage = source?.messageId === messageId;
			const clientTime = typeof progress?.time === "number" ? progress.time / 1000 : undefined;
			const clientAudible = Boolean(store?.isPlaying) && storeIsThisMessage;
			setClientPlaying(clientAudible);

			// Never two audible sources: the client's own player and ours.
			if (clientAudible) {
				if (mine?.playing) {
					await callNativeMethod("app.voicetranscript.player.pause", []);
				}
				if (clientTime !== undefined) {
					setPosition(clientTime);
					setPlaying(true);
				}
				return;
			}

			if (mine?.playing) {
				setPosition(mine.position / 1000);
				setPlaying(true);
				return;
			}

			// Idle. Park our player where the client left off, so the next line
			// click or transport press continues from the same place.
			const parked = mine && mine.ready && mine.position > 0 ? mine.position / 1000 : 0;
			const clientPausedHere =
				storeIsThisMessage && clientTime !== undefined ? clientTime : undefined;

			if (clientPausedHere !== undefined) {
				setPosition(clientPausedHere);
				if (mine?.ready && Math.abs(parked - clientPausedHere) > 1.2) {
					void callNativeMethod("app.voicetranscript.player.seek", [
						Math.round(clientPausedHere * 1000),
					]);
				}
			} else {
				setPosition(parked);
			}

			setPlaying(false);
		};

		const timer = setInterval(tick, 120);
		void tick();
		return () => {
			cancelled = true;
			clearInterval(timer);
		};
	}, [messageId]);

	useEffect(() => {
		if (active < 0 || Date.now() - lastManualScroll.current < 3000) return;
		const offset = offsets.current[active];
		if (offset === undefined) return;
		scrollRef.current?.scrollTo({ y: Math.max(0, offset - 8), animated: true });
	}, [active]);

	const seek = useCallback(
		(seconds: number) => {
			try {
				const native = getNativeModule<Record<string, unknown>>("MediaPlayerManager");
				(native.pauseAllMediaPlayers as () => void)?.call(native);
			} catch {}
			void callNativeMethod("app.voicetranscript.player.play", [url, Math.max(0, Math.round(seconds * 1000))]);
			setPosition(seconds);
			setPlaying(true);
			lastManualScroll.current = 0;
		},
		[url],
	);

	const toggle = useCallback(() => {
		if (clientPlaying) {
			const native = getNativeModule<Record<string, unknown>>("MediaPlayerManager");
			const method = playing ? native.pauseCurrentPlayer : native.playCurrentPlayer;
			try {
				(method as () => void)?.call(native);
			} catch {}
			return;
		}

		if (playing) {
			void callNativeMethod("app.voicetranscript.player.pause", []);
			setPlaying(false);
		} else {
			void callNativeMethod("app.voicetranscript.player.play", [url, Math.round(position * 1000)]);
			setPlaying(true);
		}
	}, [clientPlaying, playing, position, url]);

	const close = useCallback(() => {
		void callNativeMethod("app.voicetranscript.player.pause", []);
		onClose();
	}, [onClose]);

	const header = (
		<View style={{ flexDirection: "row", alignItems: "center", paddingHorizontal: 14, paddingTop: 12, paddingBottom: 8 }}>
			<Text style={{ color: colors.text, fontSize: 13, fontWeight: "600", letterSpacing: 0.3 }}>TRANSCRIPT</Text>
			<Text style={{ color: colors.muted, fontSize: 12, marginLeft: 8 }}>
				{message.author?.username ?? ""}
				{attachment?.duration_secs ? ` · ${clock(attachment.duration_secs)}` : ""}
			</Text>
			<View style={{ flex: 1 }} />
			{transcript.status === "working" ? (
				<View style={{ width: 16, height: 16, alignItems: "center", justifyContent: "center" }}>
					<ActivityIndicator size={12} color={colors.muted} />
				</View>
			) : null}
			<Pressable onPress={close} hitSlop={12} style={{ marginLeft: 12 }}>
				<Text style={{ color: colors.close, fontSize: 18, lineHeight: 20 }}>×</Text>
			</Pressable>
		</View>
	);

	let body;
	if (transcript.status === "working") {
		body = (
			<View style={{ paddingHorizontal: 14, paddingVertical: 18 }}>
				<Text style={{ color: colors.muted, fontSize: 13 }}>Transcribing on device…</Text>
			</View>
		);
	} else if (transcript.status === "error") {
		body = (
			<View style={{ paddingHorizontal: 14, paddingVertical: 18 }}>
				<Text style={{ color: "#f23f43", fontSize: 13 }}>Transcription failed: {transcript.error}</Text>
			</View>
		);
	} else {
		body = (
			<ScrollView
				ref={scrollRef as never}
				style={{ maxHeight: 232 }}
				contentContainerStyle={{ paddingHorizontal: 10, paddingTop: 2, paddingBottom: 8 }}
				showsVerticalScrollIndicator
				onScrollBeginDrag={() => {
					lastManualScroll.current = Date.now();
					setAutoScroll(false);
				}}
				onMomentumScrollEnd={() => setAutoScroll(true)}
			>
				{transcript.lines.map((line, index) => {
					const isActive = index === active;
					return (
						<Pressable
							key={`${line.start}-${index}`}
							onPress={() => seek(line.start)}
							onLayout={event => {
								offsets.current[index] = event.nativeEvent.layout.y;
							}}
							style={{
								flexDirection: "row",
								paddingVertical: 5,
								paddingHorizontal: 8,
								marginBottom: 1,
								borderLeftWidth: 3,
								borderLeftColor: isActive ? BRAND : "transparent",
								backgroundColor: isActive ? colors.activeBackground : "transparent",
								borderRadius: 4,
							}}
						>
							<Text
								style={{
									color: BRAND,
									fontSize: 15,
									lineHeight: 21,
									width: 14,
									fontWeight: "700",
								}}
							>
								{isActive ? "▸" : ""}
							</Text>
							<Text
								style={{
									flex: 1,
									color: isActive ? colors.text : colors.muted,
									fontSize: 15,
									lineHeight: 21,
								}}
							>
								{line.words.map(word => word.word).join(" ")}
							</Text>
						</Pressable>
					);
				})}
			</ScrollView>
		);
	}

	return (
		<View
			style={{
				backgroundColor: colors.card,
				borderRadius: 14,
				borderWidth: 1,
				borderColor: colors.border,
				overflow: "hidden",
				elevation: 12,
				shadowColor: "#000",
				shadowOpacity: 0.25,
				shadowRadius: 12,
				shadowOffset: { width: 0, height: 4 },
			}}
		>
			{header}
			{body}
			<View
				style={{
					flexDirection: "row",
					alignItems: "center",
					paddingHorizontal: 14,
					paddingVertical: 10,
					borderTopWidth: 1,
					borderTopColor: colors.border,
				}}
			>
				<Pressable onPress={toggle} hitSlop={10} style={{ width: 30, height: 30, alignItems: "center", justifyContent: "center" }}>
					<Text style={{ color: BRAND, fontSize: 16 }}>{playing ? "❚❚" : "▶"}</Text>
				</Pressable>
				<Text style={{ color: colors.muted, fontSize: 12, marginLeft: 6 }}>
					{clock(position)} / {clock(transcript.status === "done" ? transcript.duration : duration)}
				</Text>
				<View style={{ flex: 1 }} />
				<Text style={{ color: colors.muted, fontSize: 11 }}>on device</Text>
			</View>
		</View>
	);
}

interface HostProps {
	messages: Record<string, Message>;
	channelId: string;
	theme: string;
}

function TranscriptHost(props: HostProps) {
	const { messages, channelId, theme } = props;
	const [open, setOpen] = useState(false);
	const [targetId, setTargetId] = useState<string | undefined>(undefined);

	const voiceMessages = useMemo(() => {
		const list = Object.values(messages ?? {}).filter(message => voiceAttachment(message));
		list.sort((a, b) => Number(a.id) - Number(b.id));
		return list;
	}, [messages]);

	useEffect(() => {
		const timer = setInterval(() => {
			const store = storeGetter();
			const source = store?.activeMediaPlayerSource as { messageId?: string; channelId?: string } | undefined;
			if (store?.isPlaying && source?.channelId === channelId && source.messageId) {
				if (voiceMessages.some(message => String(message.id) === source.messageId)) {
					setTargetId(source.messageId);
					setOpen(true);
				}
			}
		}, 700);
		return () => clearInterval(timer);
	}, [channelId, voiceMessages]);

	if (voiceMessages.length === 0) return null;

	const target = voiceMessages.find(message => String(message.id) === targetId) ?? voiceMessages[voiceMessages.length - 1];
	if (!target) return null;

	return (
		<View pointerEvents="box-none" style={{ position: "absolute", left: 0, right: 0, top: 0, bottom: 0 }}>
			{open ? (
				<View style={{ position: "absolute", left: 10, right: 10, bottom: 104 }}>
					<TranscriptPanel key={String(target.id)} message={target} theme={theme} onClose={() => setOpen(false)} />
				</View>
			) : (
				<Pressable
					onPress={() => {
						setTargetId(String(target.id));
						setOpen(true);
					}}
					style={{
						position: "absolute",
						right: 14,
						bottom: 150,
						width: 44,
						height: 44,
						borderRadius: 22,
						backgroundColor: BRAND,
						alignItems: "center",
						justifyContent: "center",
						elevation: 8,
					}}
				>
					<Text style={{ color: "#fff", fontSize: 18 }}>♪</Text>
				</Pressable>
			)}
		</View>
	);
}

interface Host {
	react: { ReactJSXRuntime: Record<string, unknown>; React: typeof React };
	patcher: { instead: (o: unknown, k: string, h: unknown) => unknown };
}

export default plugin({
	start() {
		const host = valenced as unknown as Host;

		getModules(withProps("useMediaPlayerManagerStore"), (exports: Record<string, unknown>) => {
			mediaStore = exports.useMediaPlayerManagerStore as Record<string, unknown> | undefined;
		});

		const fragment = host.react.React.Fragment;

		const inspect = (args: unknown[], element: unknown) => {
			const props = args[1] as { messages?: { _map?: unknown }; channel?: { id?: string }; theme?: string } | undefined;
			const map = props?.messages?._map;
			if (!map) return;
			if (!Object.keys(props ?? {}).includes("screenIndex")) return;
			const messages = (map instanceof Map ? Object.fromEntries(map) : map) as Record<string, Message>;
			const rendered = host.react.React.createElement(
				TranscriptHost,
				{
					messages,
					channelId: String(props?.channel?.id ?? ""),
					theme: String(props?.theme ?? "dark"),
				},
			);
			return host.react.React.createElement(fragment, null, element, rendered);
		};

		for (const key of ["jsx", "jsxs"]) {
			const undo = host.patcher.instead(
				host.react.ReactJSXRuntime,
				key,
				(args: unknown[], orig: (...a: unknown[]) => unknown) => {
					const original = orig(...args);
					try {
						return inspect(args, original) ?? original;
					} catch {
						return original;
					}
				},
			);
			if (typeof undo === "function") cleanups.push(undo as () => void);
		}

		console.log("[transcript] panel installed");
	},
	stop() {
		mediaStore = undefined;
		while (cleanups.length) cleanups.pop()?.();
	},
});

declare module "@valenced/modules/native" {
	export interface NativeMethods {
		"app.voicetranscript.diagnostics": [[], string];
		"app.voicetranscript.start": [[url: string], string];
		"app.voicetranscript.poll": [[id: string], string];
		"app.voicetranscript.player.play": [[url: string, from: number], string];
		"app.voicetranscript.player.pause": [[], string];
		"app.voicetranscript.player.seek": [[position: number], string];
		"app.voicetranscript.player.state": [[], string];
	}
}
