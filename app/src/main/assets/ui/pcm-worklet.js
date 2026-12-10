class PcmWorkletProcessor extends AudioWorkletProcessor {
    constructor() {
        super();
        this._buf = new Int16Array(2048);
        this._offset = 0;
    }

    process(inputs) {
        const input = inputs[0] && inputs[0][0];
        if (!input) return true;

        for (let i = 0; i < input.length; i++) {
            const s = Math.max(-1, Math.min(1, input[i]));
            this._buf[this._offset++] = s < 0 ? s * 0x8000 : s * 0x7fff;
            if (this._offset >= this._buf.length) {
                const chunk = this._buf.buffer;
                this.port.postMessage(chunk, [chunk]);
                this._buf = new Int16Array(2048);
                this._offset = 0;
            }
        }
        return true;
    }
}

registerProcessor('pcm-worklet', PcmWorkletProcessor);