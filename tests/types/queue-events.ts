import {
  IoredisListener,
  QueueEventName,
  QueueEventsListener,
  queueEventNames,
} from '../../dist/type-tests';

type Equal<A, B> =
  (<T>() => T extends A ? 1 : 2) extends <T>() => T extends B ? 1 : 2
    ? true
    : false;
function expectType<T extends true>() {}

type BullMQQueueEventName = Exclude<
  keyof QueueEventsListener,
  keyof IoredisListener
>;

expectType<Equal<QueueEventName, BullMQQueueEventName>>();
expectType<Equal<(typeof queueEventNames)[number], QueueEventName>>();
expectType<'error' extends QueueEventName ? true : false>();
expectType<Equal<Extract<QueueEventName, keyof IoredisListener>, never>>();

const eventNames: readonly QueueEventName[] = queueEventNames;
void eventNames;
