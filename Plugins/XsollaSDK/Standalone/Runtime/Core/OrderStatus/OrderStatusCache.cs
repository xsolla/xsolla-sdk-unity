using System;
using System.Collections;
using System.Collections.Generic;
using UnityEngine;

namespace Xsolla.Core
{
	internal static class OrderStatusCache
	{
		/// <summary>
		/// The last status seen per order, guarded by a lock: the plain .NET SDK answers requests on worker threads.
		/// </summary>
		private static readonly Dictionary<long, OrderStatus> Items = new Dictionary<long, OrderStatus>();

		public static bool TryPerform(long orderId, Action<OrderStatus> callback)
		{
			if (orderId <= 0)
				throw new ArgumentException("Order id must be positive number", nameof(orderId));

			var status = GetCompleted(orderId);
			if (status == null)
				return false;

			CoroutinesExecutor.Run(PerformSuccess(status, callback));
			return true;
		}

		public static void UpdateStatus(OrderStatus orderStatus)
		{
			if (orderStatus == null)
				throw new ArgumentNullException(nameof(orderStatus));

			if (orderStatus.order_id <= 0)
				throw new ArgumentException("Order id must be positive number", nameof(orderStatus.order_id));

			lock (Items)
				Items[orderStatus.order_id] = orderStatus;
		}

		private static OrderStatus GetCompleted(long orderId)
		{
			OrderStatus orderStatus;
			lock (Items)
			{
				if (!Items.TryGetValue(orderId, out orderStatus))
					return null;
			}

			return orderStatus.status == "done"
				? orderStatus
				: null;
		}

		private static IEnumerator PerformSuccess(OrderStatus status, Action<OrderStatus> callback)
		{
			yield return new WaitForSecondsRealtime(0.1f);
			callback?.Invoke(status);
		}
	}
}