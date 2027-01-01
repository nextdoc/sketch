import { readFileSync } from 'node:fs';
import * as z from 'zod';

type Flow = { from: string; to: string; request?: string; event?: string };
type Model = {
  flows: Flow[];
  stores: Record<string, string[]>;
  schemas: Record<string, z.core.JSONSchema.JSONSchema>;
};

const model: Model = JSON.parse(readFileSync(new URL('./schemas.json', import.meta.url), 'utf8'));
const validators = new Map(Object.entries(model.schemas).map(([name, schema]) =>
  [name, z.fromJSONSchema(schema)] as const));

export function validate<T>(name: string, value: T): T {
  const validator = validators.get(name);
  if (!validator) throw new Error(`Missing schema: ${name}`);
  const result = validator.safeParse(value);
  if (!result.success) throw new Error(`${name}: ${result.error.message}`, { cause: result.error });
  return value;
}

// Like run.clj, check the route and payload on send, then the acting
// participant's stores after the handler, including steps that send nothing.
export function actor(name: string, stores: Record<string, () => unknown> = {}) {
  const state = model.stores[name];
  if (!Array.isArray(state)) throw new Error(`Unknown actor: ${name}`);
  return {
    send<T>(to: string, message: string, payload: T): T {
      const [route, ...others] = model.flows.filter(flow => {
        if (flow.request && message === `${flow.request}-response`) {
          return flow.from === to && flow.to === name;
        }
        return flow.from === name && flow.to === to &&
          message === (flow.request ? `${flow.request}-request` : flow.event);
      });
      if (!route || others.length) throw new Error(`Expected one flow: ${name} -> ${to} (${message})`);
      // The actor handling a request owns both the request and response schemas.
      return validate(`${route.to}/${message}`, payload);
    },

    step<T>(handler: () => T): T {
      const result = handler();
      for (const store of state) {
        const snapshot = stores[store];
        if (!snapshot) throw new Error(`Missing store: ${name}/${store}`);
        validate(`${name}/${store}`, snapshot());
      }
      return result;
    },
  };
}
