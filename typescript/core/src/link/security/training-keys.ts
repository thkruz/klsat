/**
 * The same values as link-keys.training.json of the Kotlin port; a test compares them.
 * Public training keys. They are published on purpose, are not secret and protect nothing. Never use them outside a simulation.
 */
export const TRAINING_KEYS = {
  format: 'klgs-link-keys', version: 1, publicTraining: true,
  keys: [
    { id: 1, kind: 'master', state: 'active', hex: '5506b6f05e569376bab3d8088483b0fa7ecdc56328eccb481f2bd28341873825' },
    { id: 128, kind: 'session', state: 'active', hex: '2d9f9154ac54cfdf3a76d63b3aee8c6954d42173e6fb1d93f1af35bd8d4dc6b4' },
    { id: 129, kind: 'session', state: 'active', hex: '3b5e21be88ad8ca7d51caeed9a4a007660ed4ba962d45249870be3098ae3e09d' },
    { id: 130, kind: 'session', state: 'active', hex: 'c547e812908f2e31fb65d2bf2fd5d0f21c90a06817f12bd1d680f5fb4fcb898d' },
    { id: 131, kind: 'session', state: 'active', hex: 'b253a3325c5a1cbd62d96f8d8a220379075b277d2138a93ddc3b33ded053a8bb' },
    { id: 132, kind: 'session', state: 'active', hex: '47b19bfa8c418bcaf4e1703949100d161b24af51247048126d34c730362b2c3e' },
    { id: 133, kind: 'session', state: 'active', hex: '828c1cea704e6560078edfe4fa90706b727336812ea0b41393af940439b3c865' },
  ],
};
